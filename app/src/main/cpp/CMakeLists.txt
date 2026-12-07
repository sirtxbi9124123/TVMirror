cmake_minimum_required(VERSION 3.22.1)
project(airplayreceiver C)

set(TP ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party)
set(UX ${TP}/UxPlay/lib)
set(PL ${TP}/libplist)

# OpenSSL (libcrypto) from Google's NDK third-party prefab package
find_package(openssl REQUIRED CONFIG)

# ---------------------------------------------------------------- libplist
add_library(plist STATIC
    ${PL}/src/base64.c ${PL}/src/bplist.c ${PL}/src/bytearray.c ${PL}/src/common.c
    ${PL}/src/hashtable.c ${PL}/src/jplist.c ${PL}/src/jsmn.c ${PL}/src/oplist.c
    ${PL}/src/out-default.c ${PL}/src/out-limd.c ${PL}/src/out-plutil.c ${PL}/src/plist.c
    ${PL}/src/ptrarray.c ${PL}/src/time64.c ${PL}/src/xplist.c
    ${PL}/libcnary/node.c ${PL}/libcnary/node_list.c)
target_include_directories(plist PUBLIC ${PL}/include PRIVATE ${PL}/src ${PL}/libcnary/include)
target_compile_definitions(plist PRIVATE PACKAGE_VERSION="2.8.1" HAVE_STRNDUP HAVE_MEMMEM
    HAVE_STRPTIME HAVE_TM_TM_GMTOFF HAVE_TM_TM_ZONE _GNU_SOURCE)
target_compile_options(plist PRIVATE -w)

# ---------------------------------------------------------------- UxPlay lib
file(GLOB UX_SRC ${UX}/*.c ${UX}/playfair/*.c ${UX}/fairplay_v2/*.c ${UX}/llhttp/*.c)

add_library(airplay-native SHARED
    ${UX_SRC}
    dnssd_android.c
    airplay_jni.c)

target_include_directories(airplay-native PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR} ${UX} ${UX}/playfair ${UX}/fairplay_v2 ${UX}/llhttp)

target_compile_definitions(airplay-native PRIVATE
    NOHOLD PLIST_210 PLIST_230 STANDALONE TARGET_POSIX _LINUX _REENTRANT _GNU_SOURCE
    OPENSSL_API_COMPAT=0x10101000L)

target_compile_options(airplay-native PRIVATE -O2 -Wno-unused-parameter -Wno-unused-variable
    -Wno-unused-function -Wno-deprecated-declarations)

target_link_libraries(airplay-native plist openssl::crypto log android)
