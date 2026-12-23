// A library packaged as libfoo.so whose ELF DT_SONAME is libfoo.so.N, referenced by another library's DT_NEEDED
// or dlopen("libfoo.so.N"): Android APKs only package *.so files, while cross-compiled libraries (e.g. Zig/CMake)
// often embed a versioned SONAME. Like Android bionic, bare names match already-loaded libraries by DT_SONAME
// (oldest/first-loaded winning on duplicates), on-disk search is strictly by filename, and path loads match by
// file/inode rather than DT_SONAME.
// Built eight times (build.sh):
//   libsonamedep.so     (-DDEP1,    soname libsonamedep.so.1)
//   libsonamedep_dup.so (-DDEP1DUP, soname libsonamedep.so.1; loaded after dep1 to verify first-loaded wins)
//   libsonameuser.so    (-DUSER1,   DT_NEEDED libsonamedep.so.1; preloaded before user)
//   libsonamedep2.so    (-DDEP2,    soname libsonamedep2.so.2)
//   libsonameuser2.so   (-DUSER2,   DT_NEEDED libsonamedep2.so.2; must fail if dep2 is not preloaded)
//   libsonamedep3.so    (-DDEP3,    soname libsonamedep3.so.3; unloaded dlopen by SONAME must fail)
//   libsonameclash_v2.so(-DCLASH_V2,soname libsonameclash.so; must not hijack path load of libsonameclash.so)
//   libsonameclash.so   (-DCLASH,   soname libsonameclash.so; real library whose JNI_OnLoad and symbols must load)
#include <dlfcn.h>
#include <jni.h>

#if defined(DEP1)
int soname_dep1_value(void) { return 42; }
#elif defined(DEP1DUP)
int soname_dep1_value(void) { return 999; }
#elif defined(USER1)
int soname_dep1_value(void);

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_SonameFixture_user1Value(JNIEnv *env, jclass c) {
  return soname_dep1_value() + 1;
}

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_SonameFixture_dlopenLoadedBySoname(JNIEnv *env, jclass c) {
  void *h = dlopen("libsonamedep.so.1", RTLD_NOW | RTLD_NOLOAD);
  if (!h) return -1;
  int (*fn)(void) = (int (*)(void))dlsym(h, "soname_dep1_value");
  return fn ? fn() : -2;
}

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_SonameFixture_dlopenUnloadedBySoname(JNIEnv *env, jclass c) {
  if (dlopen("libsonamedep3.so.3", RTLD_NOW | RTLD_NOLOAD) != NULL) return -1;
  if (dlopen("libsonamedep3.so.3", RTLD_NOW) != NULL) return -2;
  return 1;
}

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_SonameFixture_dlopenClashSource(JNIEnv *env, jclass c, jstring jname, jboolean noload) {
  const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
  void *h = dlopen(name, RTLD_NOW | (noload ? RTLD_NOLOAD : 0));
  (*env)->ReleaseStringUTFChars(env, jname, name);
  if (!h) return 0;
  int (*fn)(void) = (int (*)(void))dlsym(h, "soname_clash_source");
  return fn ? fn() : -1;
}
#elif defined(DEP2)
static int dep2_inits;
__attribute__((constructor)) static void dep2_init(void) { dep2_inits++; }
int soname_dep2_value(void) { return 99; }
int soname_dep2_inits(void) { return dep2_inits; }
#elif defined(USER2)
int soname_dep2_value(void);
int soname_dep2_inits(void);

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_SonameFixture_user2Value(JNIEnv *env, jclass c) {
  return soname_dep2_value();
}

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_SonameFixture_dep2Inits(JNIEnv *env, jclass c) {
  return soname_dep2_inits();
}

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_SonameFixture_dlopenDep2BySoname(JNIEnv *env, jclass c) {
  void *h = dlopen("libsonamedep2.so.2", RTLD_NOW | RTLD_NOLOAD);
  if (!h) return -1;
  int (*fn)(void) = (int (*)(void))dlsym(h, "soname_dep2_value");
  return fn ? fn() : -2;
}
#elif defined(DEP3)
int soname_dep3_value(void) { return 77; }
#elif defined(CLASH_V2)
int soname_clash_source(void) { return 2; }

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_SonameFixture_clashV2Value(JNIEnv *env, jclass c) {
  return soname_clash_source();
}
#elif defined(CLASH)
int soname_clash_source(void) { return 1; }

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_SonameFixture_clashValue(JNIEnv *env, jclass c) {
  return soname_clash_source();
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
  JNIEnv *env;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  jclass c = (*env)->FindClass(env, "dev/apksim/composeapp/SonameFixture");
  if (!c) return JNI_ERR;
  jfieldID f = (*env)->GetStaticFieldID(env, c, "clashRealOnLoadRan", "Z");
  if (!f) return JNI_ERR;
  (*env)->SetStaticBooleanField(env, c, f, JNI_TRUE);
  return JNI_VERSION_1_6;
}
#endif
