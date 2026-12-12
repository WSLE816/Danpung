/* 공개 호스트 ABI에 전달할 독립 LE DCP2 직렬화. */
#ifndef CP_TEST_POLICY_H
#define CP_TEST_POLICY_H
#include "d_carplay_host.h"
#include <assert.h>
#include <string.h>
static inline void test_frame(uint8_t f[24], int mode, int caps, int width, int flags) {
    memset(f,0,24);
    memcpy(f,"2PCD",4);
    f[4]=2; f[5]=(uint8_t)mode; f[7]=0; f[21]=255;
    for(unsigned i=0;i<4;++i) f[8+i]=(uint8_t)((uint32_t)caps>>(8*i));
    f[12]=(uint8_t)width; f[13]=(uint8_t)(width>>8);
    f[14]=(uint8_t)flags; f[15]=(uint8_t)(flags>>8);
}
#endif
