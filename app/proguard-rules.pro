# Release builds run with R8 full mode. Keep rules here only for classes whose
# reflection-based usage R8 cannot model; library consumer rules (Retrofit, Media3)
# and R8's built-in kotlinx.serialization support cover the rest.

# Retrofit resolves each suspend method's response type from the method's
# generic signature (Continuation<Dto>) reflectively, at first call. R8 full
# mode rewrites generic signatures and replaces type arguments of classes it
# does not consider pinned with java.lang.Object — the first prewarm call died
# with "unable to create converter for class java.lang.Object" before any HTTP
# left the device (dto types whose response is discarded in code, e.g.
# PrewarmStatusDto or AuthRevokeResponseDto, are the ones it eats). Keeping the
# whole api package pins every type that appears in a Retrofit signature.
-keep class com.adulthub.tv.data.api.** { *; }
-keepattributes Signature
