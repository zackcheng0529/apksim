package dev.apksim.composeapp

/**
 * testapks/loader-fixture/sonamefixture.c: packaged .so files whose DT_SONAME differs from their filename
 * (libsonamedep.so -> libsonamedep.so.1, libsonamedep_dup.so -> libsonamedep.so.1, libsonamedep2.so ->
 * libsonamedep2.so.2, libsonamedep3.so -> libsonamedep3.so.3, libsonameclash_v2.so -> libsonameclash.so).
 */
object SonameFixture {
  @JvmField var clashRealOnLoadRan = false

  fun loadDep1ThenUser1() {
    System.loadLibrary("sonamedep")
    System.loadLibrary("sonameuser")
  }

  fun loadDep1Dup() {
    System.loadLibrary("sonamedep_dup")
  }

  fun loadUser2Only() {
    System.loadLibrary("sonameuser2")
  }

  fun loadDep2() {
    System.loadLibrary("sonamedep2")
  }

  fun loadClashV2() {
    System.loadLibrary("sonameclash_v2")
  }

  fun loadClash() {
    System.loadLibrary("sonameclash")
  }

  @JvmStatic external fun user1Value(): Int
  @JvmStatic external fun dlopenLoadedBySoname(): Int
  @JvmStatic external fun dlopenUnloadedBySoname(): Int
  @JvmStatic external fun dlopenClashSource(name: String, noload: Boolean): Int
  @JvmStatic external fun user2Value(): Int
  @JvmStatic external fun dep2Inits(): Int
  @JvmStatic external fun dlopenDep2BySoname(): Int
  @JvmStatic external fun clashV2Value(): Int
  @JvmStatic external fun clashValue(): Int
}
