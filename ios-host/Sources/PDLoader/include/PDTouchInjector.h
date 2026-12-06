#ifndef PDTouchInjector_h
#define PDTouchInjector_h
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/// Called on the main thread. sourceWidth/sourceHeight are the Android receiver's
/// negotiated display dimensions from the MODE packet. Returns 1 if dispatched.
int PDTouchInject(uint8_t kind, uint8_t phase, int16_t x, int16_t y,
                  int16_t dx, int16_t dy, uint16_t sourceWidth, uint16_t sourceHeight);
/// Clears all active synthetic touches after disconnect or application deactivation.
void PDTouchCancelAll(void);
#ifdef __cplusplus
}
#endif
#endif
