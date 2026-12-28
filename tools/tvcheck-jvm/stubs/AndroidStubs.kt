// JVM stand-ins for the three Android types the TV buffer layer touches. Nothing here is part of
// the product: they exist so the real sources compile and run on a plain JDK without Gradle.
package android.app

class ActivityManager(val isLowRamDevice: Boolean = false)
