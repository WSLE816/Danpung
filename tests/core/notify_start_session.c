/* Java 작업자의 준비 파일, 게이트, 실제 프로세스 소유자로 iAP2 응답을 판정한다. */
#include "d_carplay_host.h"
#include <assert.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
int main(int argc, char **argv) {
    assert(argc==3);
    char dir[PATH_MAX], control[PATH_MAX];
    assert(realpath(".",dir) && realpath("..",control));
    DcpThemeFiles *theme=dcp_theme_open((uint8_t *)dir,strlen(dir),(uint8_t *)control,strlen(control));
    assert(theme);
    unsigned now=(unsigned)strtoul(argv[2],NULL,10);
    int n=dcp_theme_validate(theme,NULL,0,now);
    if(!strcmp(argv[1],"absent")) assert(n<0);
    else {
        assert(n>0 && n<=512);
        if(!strcmp(argv[1],"accept")) {
            uint8_t data[513]; FILE *f=fopen("danpung-theme.reply","rb");assert(f);
            assert(fread(data,1,sizeof data,f)==(size_t)n && !fclose(f));
            assert(fwrite(data,1,(size_t)n,stdout)==(size_t)n);
        } else assert(!strcmp(argv[1],"refuse"));
    }
    dcp_theme_close(theme);
    return 0;
}
