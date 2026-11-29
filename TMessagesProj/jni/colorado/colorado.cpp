#include <string_view>
#include <dirent.h>
#include <unistd.h>
#include <zlib.h>

#include "colorado.h"
#include "logging.h"
#include "obfs-string.h"
#include "utils.h"

void kill_self() {
    kill(getpid(), SIGKILL);
}

bool check_signature() {
    // Privacy fork patch: upstream binds startup to the official signing
    // certificate (CERT_HASH/CERT_SIZE in colorado.h) and SIGKILLs the
    // process on mismatch. This fork is signed with its own key, so the
    // check is disabled; otherwise the app kills itself in JNI_OnLoad.
    return true;
}