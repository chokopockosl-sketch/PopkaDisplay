#ifndef PDLoader_h
#define PDLoader_h

#import "PDTouchInjector.h"

#ifdef __cplusplus
extern "C" {
#endif

/// Referenced by the Swift entry point so the constructor object is kept by the linker.
void PDLoaderForceLink(void);

#ifdef __cplusplus
}
#endif

#endif
