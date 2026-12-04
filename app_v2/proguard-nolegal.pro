# ProGuard/R8 rules specific to the noLegal flavor.
# Wired only via the noLegal productFlavor proguardFiles - never applied to
# standard/lite/photos/legacy/vr, which do not depend on NewPipeExtractor.

# NewPipeExtractor (com.github.TeamNewPipe:NewPipeExtractor) pulls Rhino (Mozilla
# Rhino JS engine). Rhino references optional JVM classes that are absent on Android:
#   - Rhino's JavaToJSONConverters reflects over java.beans.* (no Beans API on Android)
#   - Rhino registers a javax.script.ScriptEngineFactory service we do not use
# (jsoup's optional com.google.re2j.* -dontwarn rules live in shared app_v2/proguard-rules.pro.)
# These code paths are never exercised at runtime, so suppressing the missing-class
# warnings is safe.
-dontwarn java.beans.BeanDescriptor
-dontwarn java.beans.BeanInfo
-dontwarn java.beans.IntrospectionException
-dontwarn java.beans.Introspector
-dontwarn java.beans.PropertyDescriptor
-dontwarn javax.script.**
