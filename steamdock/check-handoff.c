/* Orion: feeds the file the app's code wrote to the dock's own parser (check-handoff.sh) */
#include <stdio.h>
#include <string.h>
#include "auth.h"

int main(int argc, char **argv)
{
    static unsigned char bytes[DOCK_AUTH_MAX];
    struct dock_auth auth;
    FILE *file = argc > 1 ? fopen(argv[1], "rb") : NULL;
    if (!file) return 2;
    size_t size = fread(bytes, 1, sizeof(bytes), file);
    fclose(file);
    if (!dock_auth_parse(bytes, size, &auth)) { puts("refused"); return 1; }
    printf("accepted: account=%s app=%u id=%llu token-length=%zu\n", auth.account, (unsigned)auth.app_id,
           (unsigned long long)auth.steam_id, strlen(auth.token));
    return 0;
}
