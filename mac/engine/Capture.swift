// Захват виртуального дисплея (ScreenCaptureKit): кадр — только когда что-то изменилось, сразу NV12 BT.709
// на видеочипе, размером монитора Pi. Видеоповтор macOS — снимается экран, который наш повторяет (ScreenMap). Экраны перестроились (закрыли или открыли крышку, подключили монитор) или
// поток остановился с ошибкой — захват запускается заново; тёмные кадры-вспышки, которые macOS рисует при этом, на Pi
// не идут (docs/STREAM.md, «Крышка MacBook»).
import CoreMedia
import CoreVideo
import Foundation
import ScreenCaptureKit

final class Capture: NSObject, SCStreamOutput, SCStreamDelegate, @unchecked Sendable {
  /// буфер, номер захвата, когда macOS показала бы кадр (нс), когда пришёл (нс)
  var onFrame: ((CVPixelBuffer, UInt32, UInt64, UInt64) -> Void)?
  /// Событие для журнала (перезапуск захвата и почему).
  var onNote: ((String) -> Void)?
  /// Запись первых кадров (флажок dump-frames, FrameDump) — каждый кадр захвата, отдан он или придержан.
  var dump: FrameDump?
  private var stream: SCStream?
  private var counter: UInt32 = 0
  private let queue = DispatchQueue(label: "popkad.capture", qos: .userInteractive)
  private let lock = NSLock()
  private var params: (id: CGDirectDisplayID, w: Int, h: Int, cursor: Bool)?
  private var source: CGDirectDisplayID = 0   // кого снимаем: наш дисплей или экран, который он повторяет (ScreenMap)
  private var restarting = false, stopped = false
  private var frozen = false   // крышку открыли, экран гаснет: кадры больше не отдавать (freeze)
  private var reconfiguredAt: UInt64 = 0, deliveredAt: UInt64 = 0   // для журнала freeze: началась перестройка, отдан кадр
  private var unsettledAt: UInt64 = 0   // последняя перестройка экранов, сон или пробуждение дисплея (guardFlashes)
  private var pendingRestart: DispatchWorkItem?
  private var watching = false
  /// Подписка на перестройку экранов держит не сам захват, а коробку со слабой ссылкой на него (удержана подпиской).
  /// Было 30.11: захват остановили посреди запуска (планшет за 0,3 с ушёл под стол телефона), он всё равно
  /// подписался указателем на себя, освободился — и следующая перестройка экранов (дисплей планшета вернулся)
  /// пришла в освобождённую память: программа упала (SIGSEGV в Capture.reconfigured), мышь Малинки отвалилась.
  private final class WatchBox { weak var capture: Capture?; init(_ c: Capture) { capture = c } }
  private var watchBox: Unmanaged<WatchBox>?
  // Вспышки: 1,5 с вокруг перестройки экранов придерживается на 0,25 с (очередь захвата) кадр темнее эталона. После сна
  // и пробуждения дисплея (строго) — заметно темнее, весь или по краям: macOS «отъезжает» картинкой вглубь и гасит её
  // плавно, по 15–25 % за кадр, края темнеют сильнее середины (33 → 13). При прочих перестройках (крышку открыли,
  // экраны переставлены) — только почти чёрный: там вспышка — чёрный кадр, а остальное — новая картинка (было: при
  // открытии крышки она стояла 0,2–1,6 с). Эталон — последний отданный кадр в миг события, не соседний и не до крышки.
  private var guardUntil: UInt64 = 0, strictUntil: UInt64 = 0
  private var stable: (mean: Double, edge: Double)?          // эталон
  private var delivered: (mean: Double, edge: Double)?       // последний отданный кадр
  private var held: (pb: CVPixelBuffer, id: UInt32, display: UInt64, arrive: UInt64)?
  private var hidden = (count: 0, since: UInt64(0))   // придержано подряд: сколько кадров, с какого
  private var lastHeld: (mean: Double, edge: Double)?
  private var still = 0   // придержанные кадры подряд не меняются — это новая картинка, а не анимация
  private var prevL: (mean: Double, edge: Double)?   // прошлый кадр (любой) — ещё движется ли картинка
  private var calm = 0    // после пробуждения: кадров подряд без перемен — анимация кончилась

  func start(displayID: CGDirectDisplayID, width: Int, height: Int, showsCursor: Bool) async throws {
    try await open(displayID: displayID, width: width, height: height, showsCursor: showsCursor)
    lock.withLock { params = (displayID, width, height, showsCursor) }
    if lock.withLock({ stopped }) { return }   // остановили, пока запускался, — не подписываться
    await MainActor.run { watchDisplays() }
  }

  private func open(displayID: CGDirectDisplayID, width: Int, height: Int, showsCursor: Bool) async throws {
    var display: SCDisplay?
    var map: ScreenMap?
    for _ in 0..<30 {   // новый дисплей появляется в списке не сразу
      // видеоповтор macOS: наш дисплей — копия другого экрана, его в списке нет — снимаем тот (ScreenMap)
      map = ScreenMap.of(displayID, width: width, height: height)
      let target = map?.source ?? displayID
      display = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
        .displays.first { $0.displayID == target }
      if display != nil { break }
      try await Task.sleep(nanoseconds: 100_000_000)
    }
    guard let d = display else { throw NSError(domain: "popkad", code: 3, userInfo: [NSLocalizedDescriptionKey: L("capture can't see the display", "захват не видит дисплей")]) }
    lock.withLock { source = d.displayID }
    let c = SCStreamConfiguration()
    c.width = width
    c.height = height
    if let map, map.mirrored {   // чужой стол — вписать в кадр, по краям чёрные полосы
      c.destinationRect = map.content
      onNote?("захват: дисплей \(displayID) — видеоповтор экрана \(d.displayID) (\(d.width)×\(d.height) точек) → " +
              "\(Int(map.content.width))×\(Int(map.content.height)) в кадре \(width)×\(height)")
    } else {
      onNote?("захват: дисплей \(d.displayID), \(d.width)×\(d.height) точек → \(width)×\(height)")
    }
    c.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
    c.colorMatrix = CGDisplayStream.yCbCrMatrix_ITU_R_709_2
    c.colorSpaceName = CGColorSpace.sRGB
    c.minimumFrameInterval = CMTime(value: 1, timescale: 240)   // не ограничивать: темп задаёт дисплей
    c.queueDepth = 2   // keep capture latency bounded when the encoder or system is under load
    c.showsCursor = showsCursor
    let s = SCStream(filter: SCContentFilter(display: d, excludingWindows: []), configuration: c, delegate: self)
    try s.addStreamOutput(self, type: .screen, sampleHandlerQueue: queue)
    try await s.startCapture()
    // остановили, пока поток запускался (stop уже не видел его) — остановить и его
    if lock.withLock({ if !stopped { stream = s }; return stopped }) { try? await s.stopCapture() }
  }

  func stop() async {
    let s: SCStream? = lock.withLock { stopped = true; defer { stream = nil }; return stream }
    await MainActor.run { unwatchDisplays() }
    try? await s?.stopCapture()
  }

  /// Больше ни кадра (и придержанный не отдавать): крышку открыли, экран сейчас погаснет — на приёмнике остаётся
  /// последняя картинка, а не стол, с которого macOS уводит окна на MacBook.
  var isFrozen: Bool { lock.withLock { frozen } }

  /// Экраны не перестраивались и дисплей не засыпал и не просыпался столько секунд: снимок обоев сейчас — честный
  /// (было 25.11: обои сняли в миг открытия крышки — на них осталась строка меню macOS, «белый ореол» над часами).
  func calm(_ seconds: Double) -> Bool {
    let u = lock.withLock { unsettledAt }
    return u == 0 || nowNs() - u > UInt64(seconds * 1e9)
  }

  /// Ответ — для журнала: успели ли раньше перестройки экранов и когда ушёл последний кадр.
  @discardableResult func freeze() -> String {
    let (r, d) = lock.withLock { () -> (UInt64, UInt64) in frozen = true; return (reconfiguredAt, deliveredAt) }
    let now = nowNs()   // после чтения: иначе более позднее событие уводит разность в минус
    queue.async { [weak self] in self?.held = nil }
    let before = r == 0 || now - r > 3_000_000_000 ? "до перестройки экранов"
      : String(format: "перестройка экранов началась за %.0f мс до этого", Double(now - r) / 1e6)
    return before + (d == 0 ? "" : String(format: ", последний кадр ушёл за %.0f мс до этого", Double(now - d) / 1e6))
  }

  /// Запустить захват заново: старый поток — прочь, дисплей — найти заново (после перестройки он мог сменить место).
  /// Не вышло — ещё раз через секунду, до 10 раз.
  func restart(_ why: String, strict: Bool = false) {
    guardFlashes(strict: strict)
    queue.async { [weak self] in self?.held = nil }   // новый поток сам отдаст нынешний экран (счёт придержанных — дальше)
    let go: (p: (id: CGDirectDisplayID, w: Int, h: Int, cursor: Bool), old: SCStream?)? = lock.withLock {
      guard !restarting, !stopped, let p = params else { return nil }
      restarting = true
      defer { stream = nil }
      return (p, stream)
    }
    guard let (p, old) = go else { return }
    Task {
      try? await old?.stopCapture()
      let t0 = nowNs()
      for attempt in 1...10 {
        if lock.withLock({ stopped }) { break }
        do {
          try await open(displayID: p.id, width: p.w, height: p.h, showsCursor: p.cursor)
          onNote?(String(format: "захват заново (%@) — за %.0f мс", why, Double(nowNs() - t0) / 1e6))
          break
        } catch {
          if attempt == 10 { onNote?("захват заново (\(why)) не вышел: \(error.localizedDescription)") }
          try? await Task.sleep(nanoseconds: 1_000_000_000)
        }
      }
      lock.withLock { restarting = false }
    }
  }

  // MARK: перестройка экранов

  /// Крышку закрыли или открыли, монитор добавили или убрали, наш дисплей сдвинулся или стал главным — поток
  /// ScreenCaptureKit глохнет молча (замер 24.11: закрыли крышку — кадров ноль, а полоса на дисплее бежит). Перестройка
  /// идёт пачкой событий — захват заново через 0,4 с после последнего.
  @MainActor private func watchDisplays() {
    guard !watching, !lock.withLock({ stopped }) else { return }
    watching = true
    let b = Unmanaged.passRetained(WatchBox(self))
    watchBox = b
    CGDisplayRegisterReconfigurationCallback(Capture.reconfigured, b.toOpaque())
  }

  @MainActor private func unwatchDisplays() {
    guard watching else { return }
    watching = false
    if let b = watchBox { CGDisplayRemoveReconfigurationCallback(Capture.reconfigured, b.toOpaque()); b.release(); watchBox = nil }
    pendingRestart?.cancel()
  }

  deinit {   // освободили, не отписав, — отписать здесь
    if let b = watchBox { CGDisplayRemoveReconfigurationCallback(Capture.reconfigured, b.toOpaque()); b.release() }
  }

  private static let reconfigured: CGDisplayReconfigurationCallBack = { id, flags, info in
    guard let info, let me = Unmanaged<WatchBox>.fromOpaque(info).takeUnretainedValue().capture else { return }
    me.guardFlashes()   // начало перестройки приходит раньше её кадров — с него и беречь
    if flags.contains(.beginConfigurationFlag) { me.lock.withLock { me.reconfiguredAt = nowNs() } }
    guard !flags.contains(.beginConfigurationFlag) else { return }
    let (ours, src) = me.lock.withLock { (me.params?.id, me.source) }
    let others: CGDisplayChangeSummaryFlags = [.addFlag, .removeFlag, .enabledFlag, .disabledFlag]
    let mine: CGDisplayChangeSummaryFlags = [.movedFlag, .setMainFlag, .setModeFlag, .mirrorFlag, .unMirrorFlag]
    // свой дисплей или экран, который он повторяет (видеоповтор: сменили его разрешение — кадр вписать заново)
    guard !flags.isDisjoint(with: others) || ((id == ours || id == src) && !flags.isDisjoint(with: mine)) else { return }
    me.pendingRestart?.cancel()
    let w = DispatchWorkItem { [weak me] in me?.restart("экраны перестроились") }
    me.pendingRestart = w
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.4, execute: w)
  }

  func stream(_ s: SCStream, didOutputSampleBuffer sb: CMSampleBuffer, of type: SCStreamOutputType) {
    let arrive = nowNs()
    guard type == .screen,
          let info = (CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]])?.first,
          (info[.status] as? Int) == SCFrameStatus.complete.rawValue,
          let pb = CMSampleBufferGetImageBuffer(sb) else { return }
    let display = (info[.displayTime] as? UInt64).map(machToNs) ?? arrive
    if lock.withLock({ frozen }) { if dump?.add(pb, at: arrive, delivered: false) == false { dumpDone() }; return }
    counter &+= 1
    held = nil   // пришёл новее — придержанная вспышка не нужна
    let l = Capture.luma(pb)   // всегда: первый кадр после начала перестройки бывает уже тёмным
    let (until, strictTill) = lock.withLock { (guardUntil, strictUntil) }
    let inGuard = arrive < until
    // NV12, узкий размах: чёрное — 16. Строго: весь кадр темнее эталона на 15 % или края — на 12 %; иначе — почти чёрный
    // (ярче чёрного меньше чем на 35 % эталона). Настоящая перемена — уйдёт через 0,25 с
    let moving = prevL.map { abs(l.mean - $0.mean) >= 0.12 || abs(l.edge - $0.edge) >= 0.12 } ?? true
    prevL = l
    var dark = false
    if inGuard, let st = stable, st.mean > 22 {
      dark = arrive < strictTill
        ? l.mean - 16 < (st.mean - 16) * 0.85 || (st.edge > 22 && l.edge - 16 < (st.edge - 16) * 0.88)
        : l.mean - 16 < (st.mean - 16) * 0.35
    }
    // после пробуждения анимация «доводит» картинку ещё 0,1–0,2 с (края — последние проценты): держать, пока два кадра
    // подряд не станут одинаковыми (было: этот хвост доходил до Pi)
    if !dark && hidden.count > 0 && arrive < strictTill && arrive - hidden.since < 1_000_000_000 {
      calm = moving ? 0 : calm + 1
      if calm < 2 { dark = true; lastHeld = nil; still = 0 }
    }
    if dark && calm == 0 {   // анимация меняется каждый кадр; 5 одинаковых не чёрных подряд — новая картинка
      if let p = lastHeld, abs(l.mean - p.mean) < 0.3, abs(l.edge - p.edge) < 0.3 { still += 1 } else { still = 0 }
      lastHeld = l
      if (still >= 4 && l.mean > 20) || (hidden.count > 0 && arrive - hidden.since > 1_000_000_000) {
        onNote?(String(format: "перестройка экранов: не вспышка, новая картинка — показана через %.0f мс",
                       Double(arrive - hidden.since) / 1e6))
        hidden = (0, 0)
        dark = false
        stable = l
      }
    }
    if dark {
      let f = (pb, counter, display, arrive)
      held = f
      queue.asyncAfter(deadline: .now() + .milliseconds(250)) { [weak self] in
        guard let self, let h = self.held, h.id == f.1, !self.lock.withLock({ self.frozen }) else { return }   // новее не пришло — это и есть нынешний экран
        self.held = nil
        self.onNote?(String(format: "придержанное кончилось: кадров %d, %.0f мс — последний показан через 0,25 с",
                            self.hidden.count, Double(nowNs() - self.hidden.since) / 1e6))
        self.hidden = (0, 0); self.calm = 0
        self.delivered = l; self.stable = l   // это и есть новый эталон
        self.onFrame?(h.pb, h.id, h.display, h.arrive)
      }
      if hidden.count == 0 {
        hidden.since = arrive
        onNote?(String(format: "перестройка экранов: кадры темнее (яркость %.0f, края %.0f вместо %.0f, %.0f) — придерживаю",
                       l.mean, l.edge, stable?.mean ?? 0, stable?.edge ?? 0))
      }
      hidden.count += 1
      if dump?.add(pb, at: arrive, delivered: false) == false { dumpDone() }
      return
    }
    if hidden.count > 0 {
      onNote?(String(format: "вспышка перестройки скрыта: кадров %d, %.0f мс", hidden.count, Double(arrive - hidden.since) / 1e6))
      hidden = (0, 0)
    }
    still = 0; lastHeld = nil; calm = 0
    delivered = l
    if !inGuard { stable = l }
    lock.withLock { deliveredAt = arrive }
    if dump?.add(pb, at: arrive, delivered: true) == false { dumpDone() }
    onFrame?(pb, counter, display, arrive)
  }

  private func dumpDone() {
    guard let d = dump else { return }
    dump = nil
    onNote?("запись первых кадров готова: \(d.count) кадров → \(d.path) (tools/frames_sheet)")
  }

  /// Беречь от вспышек 1,5 с: экраны перестраиваются, крышку закрыли или открыли; strict — дисплей уснул или проснулся
  /// (анимация macOS). Эталон — последний отданный кадр (если вспышку уже не придерживаем).
  func guardFlashes(strict: Bool = false) {
    let now = nowNs(), until = now + 1_500_000_000
    lock.withLock {
      unsettledAt = now
      guardUntil = max(guardUntil, until)
      if strict { strictUntil = max(strictUntil, until) }
    }
    queue.async { [weak self] in
      guard let self, self.hidden.count == 0, let d = self.delivered else { return }
      self.stable = d
    }
  }

  /// Средняя яркость кадра (NV12, плоскость Y) по сетке 48 × 27 точек — вся и по краям (по 10 % с каждой стороны);
  /// несколько микросекунд.
  private static func luma(_ pb: CVPixelBuffer) -> (mean: Double, edge: Double) {
    CVPixelBufferLockBaseAddress(pb, .readOnly)
    defer { CVPixelBufferUnlockBaseAddress(pb, .readOnly) }
    guard let base = CVPixelBufferGetBaseAddressOfPlane(pb, 0) else { return (0, 0) }
    let w = CVPixelBufferGetWidthOfPlane(pb, 0), h = CVPixelBufferGetHeightOfPlane(pb, 0)
    let bpr = CVPixelBufferGetBytesPerRowOfPlane(pb, 0)
    let p = base.assumingMemoryBound(to: UInt8.self)
    var sum = 0, edge = 0, ne = 0
    for gy in 0..<27 {
      for gx in 0..<48 {
        let v = Int(p[(gy * h / 27 + h / 54) * bpr + gx * w / 48 + w / 96])
        sum += v
        if gx < 5 || gx >= 43 || gy < 3 || gy >= 24 { edge += v; ne += 1 }
      }
    }
    return (Double(sum) / Double(27 * 48), Double(edge) / Double(ne))
  }

  func stream(_ s: SCStream, didStopWithError e: Error) {
    onNote?("захват остановлен: \(e.localizedDescription)")
    restart("поток остановился", strict: true)   // так бывает, когда дисплей уснул: дальше — анимация пробуждения
  }
}
