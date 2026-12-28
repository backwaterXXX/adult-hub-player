# Resolves the JVM jars the TV buffer layer needs from the local Gradle cache (no Gradle, no download).
KCACHE="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
TR="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/9.8.2/transforms"
pick() { find "$@" -name "*.jar" 2>/dev/null | grep -v sources | sort | tail -1; }
export KC=$(pick "$KCACHE/org.jetbrains.kotlin/kotlin-compiler-embeddable/2.4.21")
export STD=$(pick "$KCACHE/org.jetbrains.kotlin/kotlin-stdlib/2.4.21")
export SERPLG=$(pick "$KCACHE/org.jetbrains.kotlin/kotlin-serialization-compiler-plugin-embeddable/2.4.21")
export SERJSON=$(pick "$KCACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm/1.13.0")
export SERCORE=$(pick "$KCACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm/1.13.0")
export COR=$(pick "$KCACHE/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.11.0")
export CERT=$(pick "$KCACHE/org.jetbrains.kotlinx/kotlinx-coroutines-test-jvm/1.11.0")
export JUNIT=$(pick "$KCACHE/junit/junit/4.13.2")
export HAM=$(pick "$KCACHE/org.hamcrest/hamcrest-core/1.3")
export RETRO=$(pick "$KCACHE/com.squareup.retrofit2/retrofit/3.0.0")
export OKHTTP=$(pick "$TR" -name "okhttp*.jar")
export OKIO=$(pick "$KCACHE/com.squareup.okio/okio-jvm/3.18.1")
export MOCKK=$(find "$KCACHE/io.mockk" -name "*-jvm-1.14.12.jar" 2>/dev/null | grep -v sources | tr '\n' ':')
export BB=$(pick "$KCACHE/net.bytebuddy/byte-buddy/1.18.2"):$(pick "$KCACHE/net.bytebuddy/byte-buddy-agent/1.18.2"):$(pick "$KCACHE/org.objenesis/objenesis/3.4")
export KREFL=$(pick "$KCACHE/org.jetbrains.kotlin/kotlin-reflect/2.2.21")
export ANNX=$(pick "$KCACHE/androidx.annotation/annotation-jvm/1.10.0"):$(pick "$KCACHE/org.jetbrains/annotations")
export ATOMIC=$(pick "$KCACHE/org.jetbrains.kotlinx/atomicfu-jvm/0.28.0")
export RUNCP="$STD:$SERJSON:$SERCORE:$COR:$CERT:$JUNIT:$HAM:$RETRO:$OKHTTP:$OKIO:$MOCKK$BB:$KREFL:$ANNX:$ATOMIC"
export COMPILECP="$STD:$SERJSON:$SERCORE:$COR:$CERT:$JUNIT:$RETRO:$OKHTTP:$OKIO:$MOCKK$BB:$ANNX:$ATOMIC"
export JBANN=$(pick "$KCACHE/org.jetbrains/annotations/23.0.0")
