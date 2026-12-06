/*
 * PopkaDisplay in-process UIKit touch adapter.
 *
 * The touch-event construction follows the public MIT-licensed AutoTouch
 * implementation by Aethereux (https://github.com/Aethereux/AutoTouch).
 * Copyright (c) AutoTouch contributors. Used here as an independently
 * adapted implementation; see ios-host/THIRD_PARTY_NOTICES.md.
 *
 * UIKit/IOHID entry points are private SPI. Resolve them dynamically and
 * validate selectors at runtime so an unsupported iOS build fails closed.
 */
#import "PDTouchInjector.h"
#import <UIKit/UIKit.h>
#import <objc/message.h>
#import <dlfcn.h>
#import <mach/mach_time.h>
#import <mach/clock_types.h>

typedef struct __IOHIDEvent *PDIOHIDEventRef;
typedef uint32_t PDIOHIDEventField;
typedef uint32_t PDIOHIDDigitizerTransducerType;
typedef uint32_t PDIOHIDOptions;
#ifdef __LP64__
typedef double PDIOHIDFloat;
#else
typedef float PDIOHIDFloat;
#endif
typedef PDIOHIDEventRef (*PDCreateHandFn)(CFAllocatorRef, AbsoluteTime, PDIOHIDDigitizerTransducerType,
    uint32_t,uint32_t,uint32_t,uint32_t,PDIOHIDFloat,PDIOHIDFloat,PDIOHIDFloat,
    PDIOHIDFloat,PDIOHIDFloat,Boolean,Boolean,PDIOHIDOptions);
typedef PDIOHIDEventRef (*PDCreateFingerFn)(CFAllocatorRef, AbsoluteTime,uint32_t,uint32_t,uint32_t,
    PDIOHIDFloat,PDIOHIDFloat,PDIOHIDFloat,PDIOHIDFloat,PDIOHIDFloat,PDIOHIDFloat,PDIOHIDFloat,
    PDIOHIDFloat,PDIOHIDFloat,PDIOHIDFloat,Boolean,Boolean,PDIOHIDOptions);
typedef void (*PDAppendFn)(PDIOHIDEventRef,PDIOHIDEventRef);
typedef void (*PDSetIntegerFn)(PDIOHIDEventRef,PDIOHIDEventField,int);

static constexpr int kPDSlots = 10;
static constexpr uint32_t kPDRange = 1, kPDTouch = 2, kPDPosition = 4;
static constexpr PDIOHIDEventField kPDIntegratedField = (11u << 16) | 25u;
static UITouch *gTouches[kPDSlots] = {};
static int gPointerIDs[kPDSlots] = {-1,-1,-1,-1,-1,-1,-1,-1,-1,-1};
static BOOL gTerminal[kPDSlots] = {};
static uint16_t gSourceWidth = 0, gSourceHeight = 0;
static NSInteger gDragSlot = -1, gScrollSlot = -1;
static BOOL gLoggedUnavailable = NO;

static id PDCall(id target, SEL selector) {
    if (!target || ![target respondsToSelector:selector]) return nil;
    return ((id(*)(id,SEL))objc_msgSend)(target,selector);
}
static void PDCallVoid(id target, SEL selector) {
    if (target && [target respondsToSelector:selector]) ((void(*)(id,SEL))objc_msgSend)(target,selector);
}
static UIWindow *PDWindow(void) {
    UIApplication *app = UIApplication.sharedApplication;
    if (@available(iOS 13.0, *)) {
        for (UIScene *scene in app.connectedScenes) {
            if (scene.activationState != UISceneActivationStateForegroundActive || ![scene isKindOfClass:UIWindowScene.class]) continue;
            UIWindowScene *ws = (UIWindowScene *)scene;
            for (UIWindow *w in ws.windows) if (w.isKeyWindow && !w.hidden) return w;
            for (UIWindow *w in ws.windows) if (!w.hidden && w.alpha > 0) return w;
        }
    }
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    return app.keyWindow;
#pragma clang diagnostic pop
}
static BOOL PDHIDAvailable(PDCreateHandFn *hand, PDCreateFingerFn *finger, PDAppendFn *append, PDSetIntegerFn *setInt) {
    static dispatch_once_t once;
    static PDCreateHandFn h; static PDCreateFingerFn f; static PDAppendFn a; static PDSetIntegerFn s;
    dispatch_once(&once, ^{
        // IOKit is not necessarily loaded into an app/extension process yet.
        void *ioKit = dlopen("/System/Library/Frameworks/IOKit.framework/IOKit", RTLD_LAZY | RTLD_LOCAL);
        h = (PDCreateHandFn)dlsym(ioKit ?: RTLD_DEFAULT, "IOHIDEventCreateDigitizerEvent");
        f = (PDCreateFingerFn)dlsym(ioKit ?: RTLD_DEFAULT, "IOHIDEventCreateDigitizerFingerEventWithQuality");
        a = (PDAppendFn)dlsym(ioKit ?: RTLD_DEFAULT, "IOHIDEventAppendEvent");
        s = (PDSetIntegerFn)dlsym(ioKit ?: RTLD_DEFAULT, "IOHIDEventSetIntegerValue");
    });
    if (hand) *hand=h; if (finger) *finger=f; if (append) *append=a; if (setInt) *setInt=s;
    return h && f && a && s;
}
static PDIOHIDEventRef PDMakeHID(NSArray<UITouch *> *touches) {
    PDCreateHandFn handFn=nullptr; PDCreateFingerFn fingerFn=nullptr; PDAppendFn appendFn=nullptr; PDSetIntegerFn setFn=nullptr;
    if (!PDHIDAvailable(&handFn,&fingerFn,&appendFn,&setFn)) return nullptr;
    uint64_t ticks=mach_absolute_time(); AbsoluteTime ts={(UInt32)(ticks>>32),(UInt32)ticks};
    PDIOHIDEventRef hand=handFn(kCFAllocatorDefault,ts,3,0,0,kPDTouch,0,0,0,0,0,0,false,true,0);
    if (!hand) return nullptr;
    setFn(hand,kPDIntegratedField,1);

    // One hand event with one digitizer child per active finger. This is important:
    // a UIKit event containing ten UITouch objects but a one-finger HID payload is
    // still interpreted as a single contact by parts of the input stack.
    for (UITouch *touch in touches) {
        NSInteger slot=-1;
        for (int i=0;i<kPDSlots;i++) if (gTouches[i]==touch) { slot=i; break; }
        uint32_t identity=(uint32_t)(slot>=0 ? slot+1 : 1);
        CGPoint p=[touch locationInView:touch.window];
        UITouchPhase phase=touch.phase;
        uint32_t mask=(phase==UITouchPhaseMoved || phase==UITouchPhaseStationary)?kPDPosition:(kPDRange|kPDTouch);
        BOOL touching=(phase!=UITouchPhaseEnded && phase!=UITouchPhaseCancelled);
        PDIOHIDEventRef finger=fingerFn(kCFAllocatorDefault,ts,identity,identity,mask,p.x,p.y,0,0,0,5,5,1,1,1,touching,touching,0);
        if (finger) { setFn(finger,kPDIntegratedField,1); appendFn(hand,finger); CFRelease(finger); }
    }
    return hand;
}
static NSInteger PDFreeSlot(void) {
    for (int i=0;i<kPDSlots;i++) if (!gTouches[i] || gTouches[i].phase==UITouchPhaseEnded || gTouches[i].phase==UITouchPhaseCancelled) return i;
    return -1;
}
static BOOL PDFlush(NSInteger changed) {
    NSMutableArray *alive=[NSMutableArray array];
    for (int i=0;i<kPDSlots;i++) {
        UITouch *t=gTouches[i];
        if (t && ((t.phase!=UITouchPhaseEnded && t.phase!=UITouchPhaseCancelled) || i==changed || gTerminal[i])) [alive addObject:t];
    }
    if (!alive.count) return NO;
    UIApplication *app=UIApplication.sharedApplication;
    SEL eventSel=NSSelectorFromString(@"_touchesEvent");
    SEL clearSel=NSSelectorFromString(@"_clearTouches");
    SEL setHIDSel=NSSelectorFromString(@"_setHIDEvent:");
    SEL addSel=NSSelectorFromString(@"_addTouch:forDelayedDelivery:");
    if (![app respondsToSelector:eventSel] || ![app respondsToSelector:@selector(sendEvent:)]) return NO;
    UIEvent *event=((id(*)(id,SEL))objc_msgSend)(app,eventSel);
    if (!event || ![event respondsToSelector:clearSel] || ![event respondsToSelector:setHIDSel] || ![event respondsToSelector:addSel]) return NO;
    ((void(*)(id,SEL))objc_msgSend)(event,clearSel);
    PDIOHIDEventRef hid=PDMakeHID(alive);
    if (hid) { ((void(*)(id,SEL,PDIOHIDEventRef))objc_msgSend)(event,setHIDSel,hid); CFRelease(hid); }
    for (UITouch *t in alive) ((void(*)(id,SEL,id,BOOL))objc_msgSend)(event,addSel,t,NO);
    [app sendEvent:event];
    NSTimeInterval now=NSProcessInfo.processInfo.systemUptime;
    for (UITouch *t in alive) if (t.phase==UITouchPhaseBegan || t.phase==UITouchPhaseMoved) {
        ((void(*)(id,SEL,UITouchPhase))objc_msgSend)(t,@selector(setPhase:),UITouchPhaseStationary);
        ((void(*)(id,SEL,NSTimeInterval))objc_msgSend)(t,@selector(setTimestamp:),now);
    }
    return YES;
}
static UITouch *PDBegin(CGPoint p, UIWindow *window) {
    UITouch *t=[[UITouch alloc] init];
    SEL setWindow=NSSelectorFromString(@"setWindow:");
    SEL setView=NSSelectorFromString(@"setView:");
    SEL setPhase=NSSelectorFromString(@"setPhase:");
    SEL setTimestamp=NSSelectorFromString(@"setTimestamp:");
    SEL setHID=NSSelectorFromString(@"_setHidEvent:");
    SEL setLocation=NSSelectorFromString(@"_setLocationInWindow:resetPrevious:");
    if (![t respondsToSelector:setWindow] || ![t respondsToSelector:setView] ||
        ![t respondsToSelector:setPhase] || ![t respondsToSelector:setTimestamp] || ![t respondsToSelector:setLocation]) return nil;
    ((void(*)(id,SEL,id))objc_msgSend)(t,setWindow,window);
    ((void(*)(id,SEL,CGPoint,BOOL))objc_msgSend)(t,setLocation,p,YES);
    UIView *hit=[window hitTest:p withEvent:nil];
    ((void(*)(id,SEL,id))objc_msgSend)(t,setView,hit);
    ((void(*)(id,SEL,UITouchPhase))objc_msgSend)(t,setPhase,UITouchPhaseBegan);
    ((void(*)(id,SEL,NSTimeInterval))objc_msgSend)(t,setTimestamp,NSProcessInfo.processInfo.systemUptime);
    SEL tapSel=NSSelectorFromString(@"_setIsTapToClick:");
    if ([t respondsToSelector:tapSel]) ((void(*)(id,SEL,BOOL))objc_msgSend)(t,tapSel,NO);
    PDIOHIDEventRef touchHID=PDMakeHID(@[t]);
    if (touchHID && [t respondsToSelector:setHID]) {
        ((void(*)(id,SEL,PDIOHIDEventRef))objc_msgSend)(t,setHID,touchHID);
        CFRelease(touchHID);
    }
    return t;
}
static CGPoint PDPoint(int32_t x,int32_t y,UIWindow *w) {
    CGFloat sw=gSourceWidth?gSourceWidth:MAX(1,w.bounds.size.width);
    CGFloat sh=gSourceHeight?gSourceHeight:MAX(1,w.bounds.size.height);
    CGFloat px=((CGFloat)x/sw)*w.bounds.size.width;
    CGFloat py=((CGFloat)y/sh)*w.bounds.size.height;
    return CGPointMake(MIN(MAX(px,0),w.bounds.size.width),MIN(MAX(py,0),w.bounds.size.height));
}
static BOOL PDStart(NSInteger *slotOut, CGPoint p, UIWindow *w) {
    NSInteger slot=PDFreeSlot(); if(slot<0) return NO;
    UITouch *t=PDBegin(p,w); if(!t) return NO;
    gTouches[slot]=t; gPointerIDs[slot]=256+slot;
    if(!PDFlush(slot)){gTouches[slot]=nil;gPointerIDs[slot]=-1;return NO;}
    *slotOut=slot; return YES;
}
static BOOL PDMove(NSInteger slot,CGPoint p,UITouchPhase phase) {
    if(slot<0 || slot>=kPDSlots || !gTouches[slot]) return NO;
    UITouch *t=gTouches[slot]; SEL loc=NSSelectorFromString(@"_setLocationInWindow:resetPrevious:");
    ((void(*)(id,SEL,CGPoint,BOOL))objc_msgSend)(t,loc,p,NO);
    ((void(*)(id,SEL,UITouchPhase))objc_msgSend)(t,@selector(setPhase:),phase);
    ((void(*)(id,SEL,NSTimeInterval))objc_msgSend)(t,@selector(setTimestamp:),NSProcessInfo.processInfo.systemUptime);
    BOOL ok=PDFlush(slot);
    if(phase==UITouchPhaseEnded || phase==UITouchPhaseCancelled) {
        gTouches[slot]=nil; gPointerIDs[slot]=-1; gTerminal[slot]=NO;
    }
    return ok;
}
extern "C" int PDTouchInject(uint8_t kind,uint8_t phase,int16_t x,int16_t y,int16_t dx,int16_t dy,uint16_t sw,uint16_t sh) {
    if(!NSThread.isMainThread) return 0;
    UIWindow *w=PDWindow();
    if(!w || w.hidden || w.bounds.size.width<=0 || w.bounds.size.height<=0) return 0;
    gSourceWidth=sw; gSourceHeight=sh;
    if(kind==5) { NSInteger s=-1; CGPoint p=PDPoint(x,y,w); return PDStart(&s,p,w) && PDMove(s,p,UITouchPhaseEnded); }
    if(kind==2) { if(gDragSlot>=0) PDMove(gDragSlot,PDPoint(x,y,w),UITouchPhaseCancelled); gDragSlot=-1; return PDStart(&gDragSlot,PDPoint(x,y,w),w); }
    if(kind==3) return gDragSlot>=0 && PDMove(gDragSlot,PDPoint(x,y,w),UITouchPhaseMoved);
    if(kind==4) { BOOL ok=gDragSlot>=0 && PDMove(gDragSlot,PDPoint(x,y,w),UITouchPhaseEnded); gDragSlot=-1; return ok; }
    if(kind==7) {
        if(phase==1) return PDStart(&gScrollSlot,PDPoint(x,y,w),w);
        if(phase==2 && gScrollSlot>=0) return PDMove(gScrollSlot,PDPoint(x,y,w),UITouchPhaseMoved);
        if(phase==4 && gScrollSlot>=0) { BOOL ok=PDMove(gScrollSlot,PDPoint(x,y,w),UITouchPhaseEnded); gScrollSlot=-1; return ok; }
        return 0;
    }
    // RIGHT is currently represented as a single tap; the wire protocol carries no two independent finger coordinates.
    if(kind==6) { NSInteger s=-1; CGPoint p=PDPoint(x,y,w); return PDStart(&s,p,w) && PDMove(s,p,UITouchPhaseEnded); }
    if(!gLoggedUnavailable) { gLoggedUnavailable=YES; NSLog(@"[PopkaDisplayHost] touch SPI unavailable on this iOS build or no active guest window"); }
    (void)dx; (void)dy; return 0;
}

static NSInteger PDSlotForIdentifier(uint8_t identifier) {
    for (int i=0;i<kPDSlots;i++) if (gTouches[i] && gPointerIDs[i]==(int)identifier) return i;
    return -1;
}

extern "C" int PDTouchInjectMulti(const uint8_t *points,uint8_t count,uint16_t sw,uint16_t sh) {
    if(!NSThread.isMainThread || (count>0 && !points) || count>kPDSlots) return 0;
    UIWindow *w=PDWindow();
    if(!w || w.hidden || w.bounds.size.width<=0 || w.bounds.size.height<=0) return 0;
    gSourceWidth=sw; gSourceHeight=sh;
    if(count==0) return 0;

    SEL setLocation=NSSelectorFromString(@"_setLocationInWindow:resetPrevious:");
    SEL setPhase=NSSelectorFromString(@"setPhase:");
    SEL setTimestamp=NSSelectorFromString(@"setTimestamp:");
    BOOL changed=NO;

    for(uint8_t p=0;p<count;p++) {
        const uint8_t *record=points+(size_t)p*6;
        uint8_t identifier=record[0];
        uint8_t rawPhase=record[1];
        if(rawPhase>4) continue;
        int32_t x=(int32_t)((uint16_t)record[2] | ((uint16_t)record[3]<<8));
        int32_t y=(int32_t)((uint16_t)record[4] | ((uint16_t)record[5]<<8));
        CGPoint point=PDPoint(x,y,w);
        UITouchPhase phase=(UITouchPhase)rawPhase;
        NSInteger slot=PDSlotForIdentifier(identifier);

        if(phase==UITouchPhaseBegan) {
            if(slot>=0) {
                // A duplicated BEGIN frame is a retransmission, not a second finger.
                phase=UITouchPhaseMoved;
            } else {
                slot=PDFreeSlot();
                if(slot<0) continue;
                UITouch *touch=PDBegin(point,w);
                if(!touch) continue;
                gTouches[slot]=touch;
                gPointerIDs[slot]=(int)identifier;
            }
        } else if(slot<0) {
            // Recover from a lost initial packet by beginning at the latest known position.
            if(phase==UITouchPhaseEnded || phase==UITouchPhaseCancelled) continue;
            slot=PDFreeSlot();
            if(slot<0) continue;
            UITouch *touch=PDBegin(point,w);
            if(!touch) continue;
            gTouches[slot]=touch;
            gPointerIDs[slot]=(int)identifier;
            phase=UITouchPhaseBegan;
        }

        if(slot<0 || !gTouches[slot]) continue;
        UITouch *touch=gTouches[slot];
        if(phase!=UITouchPhaseBegan) {
            if(![touch respondsToSelector:setLocation] || ![touch respondsToSelector:setPhase] ||
               ![touch respondsToSelector:setTimestamp]) continue;
            ((void(*)(id,SEL,CGPoint,BOOL))objc_msgSend)(touch,setLocation,point,NO);
        }
        ((void(*)(id,SEL,UITouchPhase))objc_msgSend)(touch,setPhase,phase);
        ((void(*)(id,SEL,NSTimeInterval))objc_msgSend)(touch,setTimestamp,NSProcessInfo.processInfo.systemUptime);
        if(phase==UITouchPhaseEnded || phase==UITouchPhaseCancelled) gTerminal[slot]=YES;
        changed=YES;
    }

    if(!changed) return 0;
    BOOL ok=PDFlush(-1);
    // Ended/cancelled contacts stay in the event exactly once, then release their slots.
    for(int i=0;i<kPDSlots;i++) if(gTerminal[i]) {
        gTouches[i]=nil; gPointerIDs[i]=-1; gTerminal[i]=NO;
    }
    return ok ? 1 : 0;
}

extern "C" void PDTouchCancelAll(void) {
    if(!NSThread.isMainThread) { dispatch_async(dispatch_get_main_queue(),^{PDTouchCancelAll();}); return; }
    BOOL any=NO;
    SEL setPhase=NSSelectorFromString(@"setPhase:");
    SEL setTimestamp=NSSelectorFromString(@"setTimestamp:");
    for(int i=0;i<kPDSlots;i++) if(gTouches[i]) {
        if([gTouches[i] respondsToSelector:setPhase])
            ((void(*)(id,SEL,UITouchPhase))objc_msgSend)(gTouches[i],setPhase,UITouchPhaseCancelled);
        if([gTouches[i] respondsToSelector:setTimestamp])
            ((void(*)(id,SEL,NSTimeInterval))objc_msgSend)(gTouches[i],setTimestamp,NSProcessInfo.processInfo.systemUptime);
        gTerminal[i]=YES;
        any=YES;
    }
    if(any) PDFlush(-1);
    for(int i=0;i<kPDSlots;i++) { gTouches[i]=nil; gPointerIDs[i]=-1; gTerminal[i]=NO; }
    gDragSlot=-1; gScrollSlot=-1;
}
