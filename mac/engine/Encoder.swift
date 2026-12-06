// Аппаратный кодер HEVC (VideoToolbox, M3 Pro): режим низкой задержки (ровно ~10 мс на 2560×1440), без
// B-кадров, потолок QP, цвет BT.709 узкий. Опорный — первый и после перезапуска Pi (restart). Потерю Pi кодер чинит
// LTR: кадры, которые Pi распаковал, подтверждаются кодеру, а по просьбе Pi следующий кадр сжимается от
// подтверждённого — обычный P-кадр вместо опорного (docs/STREAM.md, «Надёжность»).
import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

final class Encoder: @unchecked Sendable {
  struct Out {
    let captureId: UInt32
    let displayNs, arriveNs, submitNs, doneNs: UInt64
    let data: Data
    let key: Bool
    let refresh: Bool       // распаковывается и после потери (опорный или от подтверждённого LTR)
    let repeated: Bool
    let ltrToken: Int?      // кадр — кандидат в LTR: подтвердить, когда Pi его распакует
  }
  var onOutput: ((Out) -> Void)?
  var onDropped: ((UInt32) -> Void)?
  /// Для мерила чёткости: исходный кадр и сжатый (в колбэке кодера, до onOutput).
  var onEncoded: ((CVPixelBuffer, CMSampleBuffer, UInt32, Int, Bool) -> Void)?

  private let session: VTCompressionSession
  private let lock = NSLock()
  private var forceKey = true
  private var forceRefresh = false
  private var acks: [Int] = []          // подтверждённые Pi, ещё не переданные кодеру
  private var anyAcked = false
  private var last: (pb: CVPixelBuffer, id: UInt32)?
  // VideoToolbox callbacks are asynchronous. Keep at most one frame in flight and one newest waiting frame;
  // replacing an older waiting frame prevents encoder backlog from turning into seconds of stale video.
  private struct PendingFrame {
    let pb: CVPixelBuffer
    let captureId: UInt32
    let displayNs: UInt64
    let arriveNs: UInt64
    let repeated: Bool
  }
  private var encoding = false
  private var newestPending: PendingFrame?
  private(set) var refreshes = 0, keys = 0

  /// referenceFrames — сколько опорных кадров держать (ReferenceBufferCount; nil — как решит кодер: до 15 и дальний LTR).
  /// Планшету — 2: декодер Qualcomm с 15 ссылками и дальним LTR молчит секундами, а опорные занимают буферы, нужные показу
  /// по расписанию (docs/TABLET.md, «Распаковщик молчит», «Ровный показ»).
  init(width: Int, height: Int, fps: Double, bitrateMbps: Double, maxQP: Int, referenceFrames: Int? = nil) throws {
    let spec: [CFString: Any] = [kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder: true,
                                 kVTVideoEncoderSpecification_EnableLowLatencyRateControl: true]
    var s: VTCompressionSession?
    let st = VTCompressionSessionCreate(allocator: nil, width: Int32(width), height: Int32(height), codecType: kCMVideoCodecType_HEVC,
                                        encoderSpecification: spec as CFDictionary, imageBufferAttributes: nil,
                                        compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &s)
    guard st == noErr, let sess = s else { throw NSError(domain: "popkad", code: 4, userInfo: [NSLocalizedDescriptionKey: "кодер: \(st)"]) }
    session = sess
    let props: [(CFString, CFTypeRef)] = [
      (kVTCompressionPropertyKey_RealTime, kCFBooleanTrue),
      (kVTCompressionPropertyKey_PrioritizeEncodingSpeedOverQuality, kCFBooleanTrue),
      (kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse),
      (kVTCompressionPropertyKey_ProfileLevel, kVTProfileLevel_HEVC_Main_AutoLevel),
      (kVTCompressionPropertyKey_ExpectedFrameRate, fps as CFNumber),
      (kVTCompressionPropertyKey_AverageBitRate, Int(bitrateMbps * 1e6) as CFNumber),
      (kVTCompressionPropertyKey_MaxAllowedFrameQP, maxQP as CFNumber),
      (kVTCompressionPropertyKey_MaxKeyFrameInterval, 0 as CFNumber),            // опорный — только по просьбе
      (kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, 0 as CFNumber),
      (kVTCompressionPropertyKey_ColorPrimaries, kCVImageBufferColorPrimaries_ITU_R_709_2),
      (kVTCompressionPropertyKey_TransferFunction, kCVImageBufferTransferFunction_ITU_R_709_2),
      (kVTCompressionPropertyKey_YCbCrMatrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2),
      (kVTCompressionPropertyKey_EnableLTR, kCFBooleanTrue),
    ]
    var all = props
    if let n = referenceFrames { all.append((kVTCompressionPropertyKey_ReferenceBufferCount, n as CFNumber)) }
    for (k, v) in all {
      let r = VTSessionSetProperty(sess, key: k, value: v)
      if r != noErr { print("кодер: \(k) не принят (\(r))") }
    }
    VTCompressionSessionPrepareToEncodeFrames(sess)
  }

  deinit { VTCompressionSessionInvalidate(session) }

  /// Pi распаковал кадр-кандидат в LTR — кодер может от него строить.
  func ack(_ token: Int) { lock.lock(); acks.append(token); anyAcked = true; lock.unlock() }

  /// Pi начал с чистого листа (перезапустился): прежние подтверждения LTR ему не годятся — опорный кадр.
  func restart() {
    lock.lock(); anyAcked = false; acks.removeAll(); forceKey = false; forceRefresh = false; lock.unlock()
    requestRecover()
  }

  /// Просьба Pi: кадр потерян — следующий от подтверждённого LTR (подтверждённых ещё нет — опорный).
  /// Экран стоит (новых кадров нет 30 мс) — последний кадр сжимается заново.
  func requestRecover() {
    lock.lock()
    if forceKey || forceRefresh { lock.unlock(); return }
    if anyAcked { forceRefresh = true } else { forceKey = true }
    lock.unlock()
    DispatchQueue.global(qos: .userInteractive).asyncAfter(deadline: .now() + .milliseconds(30)) { [self] in
      lock.lock(); let still = forceKey || forceRefresh, l = last; lock.unlock()
      if still, let l { encode(l.pb, captureId: l.id, displayNs: nowNs(), arriveNs: nowNs(), repeated: true) }
    }
  }

  func encode(_ pb: CVPixelBuffer, captureId: UInt32, displayNs: UInt64, arriveNs: UInt64, repeated: Bool = false) {
    let frame = PendingFrame(pb: pb, captureId: captureId, displayNs: displayNs, arriveNs: arriveNs, repeated: repeated)
    lock.lock()
    if encoding {
      let replaced = newestPending
      newestPending = frame
      lock.unlock()
      if let replaced { onDropped?(replaced.captureId) }
      return
    }
    encoding = true
    lock.unlock()
    encodeNow(frame)
  }

  /// Encode one frame. Completion releases the slot and immediately takes only the newest waiting frame.
  private func encodeNow(_ frame: PendingFrame) {
    let pb = frame.pb, captureId = frame.captureId
    let displayNs = frame.displayNs, arriveNs = frame.arriveNs, repeated = frame.repeated
    lock.lock()
    let key = forceKey, refresh = forceRefresh && !forceKey
    forceKey = false
    forceRefresh = false
    let newAcks = acks
    acks.removeAll()
    last = (pb, captureId)
    if key { keys += 1 } else if refresh { refreshes += 1 }
    lock.unlock()
    let submit = nowNs()
    var opts: [CFString: Any] = [:]
    if key { opts[kVTEncodeFrameOptionKey_ForceKeyFrame] = kCFBooleanTrue }
    if refresh { opts[kVTEncodeFrameOptionKey_ForceLTRRefresh] = kCFBooleanTrue }
    if !newAcks.isEmpty { opts[kVTEncodeFrameOptionKey_AcknowledgedLTRTokens] = newAcks as CFArray }
    let props: CFDictionary? = opts.isEmpty ? nil : opts as CFDictionary
    VTCompressionSessionEncodeFrame(session, imageBuffer: pb, presentationTimeStamp: CMTime(value: Int64(submit / 1000), timescale: 1_000_000),
                                    duration: .invalid, frameProperties: props, infoFlagsOut: nil) { [weak self] status, flags, sb in
      let done = nowNs()
      guard let self else { return }
      if flags.contains(.frameDropped) || status != noErr || sb == nil {
        self.lock.lock()
        if key { self.forceKey = true }
        if refresh { self.forceRefresh = true }
        self.acks.insert(contentsOf: newAcks, at: 0)   // кодер их не видел — передать со следующим
        self.lock.unlock()
        self.onDropped?(captureId)
        self.finishEncoding()
        return
      }
      let (data, isKey) = Encoder.annexB(sb!)
      self.onEncoded?(pb, sb!, captureId, data.count, repeated)
      let att = (CMSampleBufferGetSampleAttachmentsArray(sb!, createIfNecessary: false) as? [[CFString: Any]])?.first
      let token = (att?[kVTSampleAttachmentKey_RequireLTRAcknowledgementToken] as? NSNumber)?.intValue
      self.onOutput?(Out(captureId: captureId, displayNs: displayNs, arriveNs: arriveNs, submitNs: submit, doneNs: done,
                         data: data, key: isKey, refresh: isKey || refresh, repeated: repeated, ltrToken: token))
      self.finishEncoding()
    }
  }

  private func finishEncoding() {
    lock.lock()
    let next = newestPending
    newestPending = nil
    if next == nil { encoding = false }
    lock.unlock()
    if let next { encodeNow(next) }
  }

  /// Сжатый кадр VideoToolbox (NAL с длиной впереди) → Annex B; перед опорным — VPS/SPS/PPS.
  static func annexB(_ sb: CMSampleBuffer) -> (Data, Bool) {
    let start: [UInt8] = [0, 0, 0, 1]
    let notSync = ((CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: false) as? [[CFString: Any]])?.first?[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false
    var d = Data(capacity: CMSampleBufferGetTotalSampleSize(sb) + 256)
    if !notSync, let fd = CMSampleBufferGetFormatDescription(sb) {
      var n = 0
      CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(fd, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil,
                                                         parameterSetCountOut: &n, nalUnitHeaderLengthOut: nil)
      for i in 0..<n {
        var ptr: UnsafePointer<UInt8>?
        var len = 0
        CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(fd, parameterSetIndex: i, parameterSetPointerOut: &ptr, parameterSetSizeOut: &len,
                                                           parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil)
        if let ptr { d.append(contentsOf: start); d.append(ptr, count: len) }
      }
    }
    guard let bb = CMSampleBufferGetDataBuffer(sb) else { return (d, !notSync) }
    var total = 0
    var base: UnsafeMutablePointer<CChar>?
    CMBlockBufferGetDataPointer(bb, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &total, dataPointerOut: &base)
    guard let p = base else { return (d, !notSync) }
    var o = 0
    while o + 4 <= total {
      let l = Int(UInt32(bigEndian: UnsafeRawPointer(p + o).loadUnaligned(as: UInt32.self)))
      d.append(contentsOf: start)
      UnsafeRawPointer(p + o + 4).withMemoryRebound(to: UInt8.self, capacity: l) { d.append($0, count: min(l, total - o - 4)) }
      o += 4 + l
    }
    return (d, !notSync)
  }
}
