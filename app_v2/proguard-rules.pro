# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.

# Large third-party SDKs should use their own consumer rules or targeted keep contracts.
# Blanket app-side package keeps cripple R8 shrinking/obfuscation and inflate release heap/dex.

# Keep Gson-serialized persistence models that lack @SerializedName: without this R8 renames
# their fields, breaking cross-version JSON restore (Drive backup, trash metadata, game state) - S0737/S0719.
# S1157: narrowed from `-keep class .. { *; }` to the FIELD surface. Gson reflects over instance
# fields and enum constants (static fields), never over methods - so <fields> preserves the wire
# format while every method (mappers, use cases, data-class boilerplate) goes back to R8. The
# serialized roots stay referenced from code (fromJson(X::class.java)), so the classes survive.
-keepclassmembers class com.sza.fastmediasorter.domain.usecase.Backup** { <fields>; }
-keep class com.sza.fastmediasorter.data.model.TrashMetadata { *; }
-keepclassmembers class com.sza.fastmediasorter.domain.game.** { <fields>; }
# KeystorePreparedBroadcastLinkStore writes the prepared links as one encrypted Gson list that
# outlives an update, and Gson writes PreparedLinkChoice by its constant name, so a rename of
# either surface makes a stored link read back incomplete or drops its password mode.
-keepclassmembers class com.sza.fastmediasorter.domain.model.PreparedBroadcastLink { <fields>; }
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.PreparedLinkChoice { <fields>; }

# Cached file lists persist MediaFile JSON across app updates. Keep its field names stable so a
# release mapping change cannot turn an existing cache blob into an incomplete object.
-keep,allowoptimization class com.sza.fastmediasorter.domain.model.MediaFile {
    <fields>;
}

# The startup settings dump reflects every AppSettings field for support diagnostics. Keep the
# reflective fields, then retain only their names; the class name remains obfuscatable.
-keep,allowoptimization,allowobfuscation class com.sza.fastmediasorter.domain.model.AppSettings {
    <fields>;
}
-keepclassmembernames class com.sza.fastmediasorter.domain.model.AppSettings {
    <fields>;
}

# SMBJ and event bus system
-keep class com.hierynomus.** { *; }
-dontwarn com.hierynomus.**

# MBassador event bus (used by SMBJ). Narrowed from a whole-library keep to its reflective
# surface: MetadataReader reads the listener annotations and their enum/class members at run
# time, SubscriptionFactory builds the handler invocation through its SubscriptionContext
# constructor, and Filter.value() is instantiated through a no-arg constructor.
-keep @interface net.engio.mbassy.listener.** { *; }
-keepclassmembers enum net.engio.mbassy.** {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep class * implements net.engio.mbassy.dispatch.IHandlerInvocation {
    public <init>(net.engio.mbassy.subscription.SubscriptionContext);
}
-keep class * implements net.engio.mbassy.listener.IMessageFilter { <init>(); }
-dontwarn net.engio.mbassy.**

# Keep event handler methods
-keepclassmembers class * {
    @net.engio.mbassy.listener.Handler <methods>;
}

# Keep constructors needed for event subscription (critical for SMBJ)
-keepclassmembers class * {
    public <init>(net.engio.mbassy.subscription.SubscriptionContext);
}

# Keep all inner classes used in SMBJ
-keepattributes InnerClasses,Signature

# BouncyCastle (требуется для SMBJ)
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# SSHJ
-keep class net.schmizz.** { *; }
-dontwarn net.schmizz.**
-dontwarn sun.security.x509.**
-dontwarn javax.el.**

# Kotlin Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}

# Hilt
-keepclassmembers,allowobfuscation class * {
    @javax.inject.* *;
    @dagger.* *;
    <init>();
}

# JSch (SFTP) - uses reflection for crypto algorithms
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**

# Keep algorithm implementations loaded via reflection
-keep class * implements com.jcraft.jsch.Cipher { *; }
-keep class * implements com.jcraft.jsch.MAC { *; }
-keep class * implements com.jcraft.jsch.KeyExchange { *; }
-keep class * implements com.jcraft.jsch.Compression { *; }

# Apache MINA SSHD (embedded SFTP server). The I/O service factory and the security-provider
# registrars are loaded by class name, so the whole library is kept like JSch above. Every
# -dontwarn below names an optional dependency the POM marks optional or a JDK-only API that
# Android does not ship; SSHD probes for each at run time and falls back when it is absent.
-keep class org.apache.sshd.** { *; }
-dontwarn org.apache.sshd.**
-dontwarn net.i2p.crypto.eddsa.**
-dontwarn org.apache.tomcat.jni.**
-dontwarn javax.management.**
-dontwarn javax.security.auth.login.**
-dontwarn org.ietf.jgss.**
-dontwarn org.slf4j.impl.**
-dontwarn java.lang.management.**

# Apache Commons Net (FTP). No package keep: its only reflection is the Class.forName(key) in
# DefaultFTPFileEntryParserFactory, reached only when the parser key is a class name, and this
# app never configures one - a SYST reply falls through to the built-in name mapping.
-dontwarn org.apache.commons.net.**

# Google Drive API - keep only annotation-driven JSON fields instead of whole SDK packages.
-keepclassmembers class * extends com.google.api.client.util.GenericData {
    @com.google.api.client.util.Key <fields>;
}
-keepclassmembers class * extends com.google.api.client.json.GenericJson {
    @com.google.api.client.util.Key <fields>;
}
-dontwarn com.google.api.**

# Dropbox SDK - targeted keep rules (we only use files/users/auth APIs, NOT team/teamcommon).
# DO NOT use a blanket -keep class com.dropbox.core.** - it prevents R8 from stripping unused
# team management classes (GroupSummary, GroupManagementType, etc.) that cause dex2oat
# "Method processed more than once" warnings at install time.
-keep class com.dropbox.core.DbxRequestConfig { *; }
-keep class com.dropbox.core.DbxRequestConfig$Builder { *; }
-keep class com.dropbox.core.DbxException { *; }
-keep class com.dropbox.core.android.Auth { *; }
-keep class com.dropbox.core.oauth.DbxCredential { *; }
-keep class com.dropbox.core.http.OkHttp3Requestor { *; }
-keep class com.dropbox.core.v2.DbxClientV2 { *; }
# The files/users/auth/common, json, util and http families carry no package keep: the SDK
# (de)serializes through generated Jackson-streaming StoneSerializers, which is plain code R8
# traces, and trusted-certs.raw is loaded by absolute resource path. Its one reflective path,
# DbxWrappedException.executeOtherBlocks (tag() plus declared fields of a route error), runs
# only with a DbxGlobalCallbackFactory installed, which this app never does.
-keep class com.dropbox.core.DbxApiException { *; }
-keep class com.dropbox.core.InvalidAccessTokenException { *; }
# team/teamcommon are intentionally NOT kept - R8 will strip them.
# This eliminates GroupSummary$Builder and related classes from the APK.
-dontwarn com.dropbox.core.**
-dontwarn okhttp3.**
-dontwarn okio.**

# Microsoft MSAL (OneDrive)
-dontwarn com.microsoft.identity.**

# Gson (used by cloud services and Retrofit)
-keepattributes Signature
-keepattributes *Annotation*
-dontwarn sun.misc.**
-keep class * implements com.google.gson.TypeAdapter
-keep class * implements com.google.gson.TypeAdapterFactory
-keep class * implements com.google.gson.JsonSerializer
-keep class * implements com.google.gson.JsonDeserializer
-keepclassmembers,allowobfuscation class * {
  @com.google.gson.annotations.SerializedName <fields>;
}
# S0722: `-keepattributes Signature` above preserves the attribute only on classes R8 keeps, and an
# anonymous `object : TypeToken<Map<String, Long>>() {}` is not one of them - R8 erases its generic
# superclass and Gson throws `RuntimeException: Missing type parameter.` in the class initializer.
# Caught by the macrobenchmark harness on the minified standardBenchmark variant, where
# WearResourceStampStore.<clinit> crashed MainActivity at launch; the same rules build the shipped
# release APK, so this was a release crash waiting for the first caller.
#
# S3068: the rules S0722 added carried `allowobfuscation,allowshrinking`, and that qualifier is what
# kept the defect alive - `allowshrinking` takes the class out of R8's kept set, and `-keepattributes
# Signature` reaches kept classes only, so the attribute was stripped exactly as before. It reached
# production: SharedPreferencesWearSettingsMirrorStore$Companion$STAMP_MAP_TYPE$1.<init> crashed for
# real users on versionCode 260902195. These two lines are now the form Gson publishes itself and the
# form wear/proguard-rules.pro already carried, which is why the watch module never saw the crash.
# This module's own code no longer depends on them - every TypeToken here is built by
# TypeToken.getParameterized(..) - but an anonymous token inside a dependency is reached by nothing
# else. Gson ships these rules from 2.10 - keep them here until the dependency moves.
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# Keep all Kotlin data class component functions and field names
# This prevents obfuscation of constructor parameter names used by Gson
-keepclassmembers class * {
    public <init>(...);
}
-keep class kotlin.Metadata { *; }
-keepclassmembers class kotlin.Metadata {
    public <methods>;
}

# OkHttp (used by cloud services)
-dontwarn okhttp3.**
-dontwarn okio.**

# Retrofit
-keepattributes RuntimeVisibleAnnotations
-keepattributes RuntimeInvisibleAnnotations
-keepattributes RuntimeVisibleParameterAnnotations
-keepattributes RuntimeInvisibleParameterAnnotations
-keepattributes EnclosingMethod
-keepattributes Signature
-keepattributes Exceptions

# Keep Retrofit interfaces and annotations
-keepclasseswithmembers class * {
    @retrofit2.http.* <methods>;
}
-keep,allowobfuscation,allowshrinking interface retrofit2.Call
-keep,allowobfuscation,allowshrinking class retrofit2.Response
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation

# jsoup (1.24.1+ Re2jRegex optionally delegates to com.google.re2j.*, which is not bundled on Android)
-dontwarn com.google.re2j.Matcher
-dontwarn com.google.re2j.Pattern

# Remove verbose/debug logging in release (v, d only).
# WARNING: Do NOT add w() or e() here - -assumenosideeffects removes the call
# entirely from bytecode, which would suppress error/warning reporting
# (e.g. Crashlytics Timber tree, exception chaining side-effects).
-assumenosideeffects class timber.log.Timber* {
    public static *** v(...);
    public static *** d(...);
}
-assumenosideeffects class timber.log.Timber$Tree {
    public *** v(...);
    public *** d(...);
}

# ===== Android 15 edge-to-edge: strip deprecated system-bar color setters =====
# Google Play's Android-15 edge-to-edge check STATICALLY flags every invoke of the deprecated
# android.view.Window.setStatusBarColor / setNavigationBarColor, even when the caller guards it
# with if(SDK_INT<35). Confirmed: warning #2 is present on release 6222.158 (Material 1.14.0),
# attributed to the R8-inlined Material bottom-sheet helpers (o43.b/q43.b). The runtime guard is
# NOT enough for the static scanner, so the calls must be removed from release bytecode.
# Framework-level (not EdgeToEdgeUtils-level) so the strip survives R8 inlining of the Material
# wrappers and also covers androidx.activity.enableEdgeToEdge()'s own pre-29 setters.
# The app never calls these setters itself (grep-verified); bars stay transparent via
# android:statusBarColor/navigationBarColor in the app theme (pre-35 buckets).
-assumenosideeffects class android.view.Window {
    public void setStatusBarColor(int);
    public void setNavigationBarColor(int);
}

# Apache HTTP Client (используется транзитивными зависимостями)
-dontwarn javax.naming.**
-dontwarn org.ietf.jgss.**
-dontwarn org.apache.http.**

# Google Tink (используется MSAL/Nimbus JOSE)
-dontwarn com.google.crypto.tink.**

# OpenTelemetry (транзитивная зависимость MSAL)
-dontwarn io.opentelemetry.**

# FindBugs annotations
-dontwarn edu.umd.cs.findbugs.**

# Nimbus JOSE JWT (используется MSAL)
-dontwarn com.nimbusds.jose.**
-dontwarn com.yubico.yubikit.**

# ===== Gson Serialization =====
# S0385: removed the force-keep for data.repository.TestCredential** - those models are
# debug-only (consumed only under BuildConfig.DEBUG), so R8 now strips them in release
# instead of shipping a credentials-shaped model to production users.

# Keep all classes with @SerializedName annotations
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# ===== UI Reflection (CommandPanelController) =====
# Keep Android framework popup menu fields (accessed via reflection for icons)
-keep class androidx.appcompat.view.menu.** { *; }
-keepclassmembers class androidx.appcompat.widget.PopupMenu {
    <fields>;
    <methods>;
}

# ===== Glide Custom Loaders & Models =====
# Keep custom Glide model loaders and data classes
-keep class com.sza.fastmediasorter.data.network.glide.** { *; }
-keep class com.sza.fastmediasorter.domain.model.NetworkFileData { *; }
-keep class com.sza.fastmediasorter.domain.model.GoogleDriveThumbnailData { *; }
-keep class com.sza.fastmediasorter.data.cloud.models.CloudThumbnailData { *; }

# Glide uses reflection to find @GlideModule classes
-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class * extends com.bumptech.glide.module.AppGlideModule {
    <init>(...);
}
-keep public enum com.bumptech.glide.load.ImageHeaderParser$** {
    **[] $VALUES;
    public *;
}

# Glide's generated facade (GlideApp / GlideRequest / GlideRequests) no longer exists: the KSP
# processor generates only GeneratedAppGlideModuleImpl, and nothing in this app referenced the
# facade anyway. The rules that named it were also pointing at the wrong package - kapt had emitted
# it under .di - so they matched nothing even before the migration (S1338 phase 10).

# ===== ML Kit (Translation & OCR) =====
-dontwarn com.google.mlkit.**

# ===== Tesseract OCR =====
# Keep native interface classes and JNI methods
-keep class com.googlecode.tesseract.android.** { *; }
-keep class cz.adaptech.tesseract4android.** { *; }

# Keep OCR data model classes
-keepclassmembers class cz.adaptech.tesseract4android.** {
    <init>(...);
    <methods>;
}

# ===== WebView JS Bridge =====
# Keep methods annotated with @JavascriptInterface so R8 doesn't rename them.
# Without this rule, EpubSelectionBridge.onSelectionChanged() is obfuscated in release
# builds and the JS bridge silently stops working.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# ===== LocaleHelper & Localization Resources =====
# CRITICAL: Keep LocaleHelper for language switching (Android 13+)
-keep class com.sza.fastmediasorter.core.util.LocaleHelper { *; }
-keepclassmembers class com.sza.fastmediasorter.core.util.LocaleHelper {
    public <methods>;
}

# Keep all string resources for all locales (prevent R8 from removing translations)
-keep class **.R$string { *; }
-keepclassmembers class **.R$* {
    public static <fields>;
}

# Keep drawable resources referenced in layouts (prevent resource shrinking)
-keep class **.R$drawable { *; }
-keepclassmembers class **.R$drawable {
    public static <fields>;
}

# Keep SharedPreferences for language storage
-keepclassmembers class android.content.SharedPreferences {
    public <methods>;
}

# ===== OpenXR native bridge (VR flavor) =====
# Native C++ looks up XrRenderCallback.onRenderEye(IIII)V by string name via
# GetMethodID - R8 must not rename the interface or its method.
# Also keep OpenXrNative: its `external` methods are resolved by JNI class name.
-keep class com.sza.fastmediasorter.vr.openxr.XrRenderCallback { *; }
-keep interface com.sza.fastmediasorter.vr.openxr.XrRenderCallback { *; }
-keep class com.sza.fastmediasorter.vr.openxr.OpenXrNative { *; }
-keepclassmembers class com.sza.fastmediasorter.vr.openxr.OpenXrNative {
    native <methods>;
}
# S1674: these enum member names are persisted by Room, DataStore, or SharedPreferences and
# must remain readable after an update built with a different R8 mapping.
-keepclassmembernames enum com.sza.fastmediasorter.data.cloud.CloudProvider {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.BroadcastLinkPasswordMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.SettingsRestoreMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.launcher.AppCategoryColor {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.DisplayMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.BackgroundAudioExitBehavior {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.MediaType {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.PrefetchCacheMultiplier {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ResourceGridCellSize {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ResourceType {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ScreenType {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.SortMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.StreamingCacheCleanupMode {
    <fields>;
}
# S3040: both constants travel inside manifest.json in Google Drive AppData and are read back by
# name on ANOTHER device, which may run a build with a different R8 mapping - the strictest case of
# the rule above, since the two ends are not even the same installation.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.transfer.CrossDevicePayloadKind {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketStatus {
    <fields>;
}
# S2364: both of the rules below named a class that does not exist. The enums are nested, so their
# real R8 names carry `$`, and R8 ignores a rule matching nothing in silence - each protected
# nothing from the day it was written while the gate reported it as a satisfied contract.
# SearchableLanguagePickerDialog.Mode round-trips through a Bundle, kept for the lexical reason
# spelled out on the welcome explainer below; StreamsViewModel.SortMode decodes a name persisted in
# the "streams_session" DataStore, so its round trip really does cross an update.
-keepclassmembernames enum com.sza.fastmediasorter.ui.dialog.SearchableLanguagePickerDialog$Mode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.streams.StreamsViewModel$SortMode {
    <fields>;
}
# S2363-adjacent, found by assert-enum-persistence-contract during the release-35 sweep.
# DeviceProfileType.name is written into the Room column DeviceProfileEntity.type and read back
# with valueOf in DeviceProfileLocalDataSource.toDomain(), which carries no runCatching - so a
# row written under one R8 mapping and read under the next would throw rather than degrade.
-keepclassmembernames enum com.sza.fastmediasorter.data.model.DeviceProfileType {
    <fields>;
}
# The welcome explainer passes its mode as mode.name through a Bundle and resolves it with
# valueOf. That round trip stays inside one build, so it cannot break across an update the way
# the Room column can - the rule is here because the contract is lexical: an enum resolved by
# name carries the rule, and arguing the exception per call site is how the Room case was missed.
-keepclassmembernames enum com.sza.fastmediasorter.ui.welcome.WelcomeEnableAllExplainerDialogFragment$Mode {
    <fields>;
}
# S2364: seven enums the gate could not see until it resolved a `.name` receiver by its declared
# type instead of by its identifier spelling. Every one of them writes its constant name into a
# DataStore key or value, so an R8 remap orphans what the user already stored.
# DeliverableSet names the DataStore keys "delivery_installed_<name>" and "delivery_stamp_<name>"
# in InstalledSetMarkerStore, and also the on-disk marker directory entry.
-keepclassmembernames enum com.sza.fastmediasorter.domain.delivery.DeliverableSet {
    <fields>;
}
# GameMode.name is the value under "embedded_game_mode"; GameMode.fromStorageName degrades to
# CLASSIC on an unknown name, so a remap silently resets the chosen game skin instead of throwing.
-keepclassmembernames enum com.sza.fastmediasorter.domain.game.GameMode {
    <fields>;
}
# CommandGroup.name builds the preference key "keybinding__<name>" in KeybindingRemapViewModel,
# so a remap orphans the user's remapped key bindings.
-keepclassmembernames enum com.sza.fastmediasorter.domain.input.CommandGroup {
    <fields>;
}
# LauncherOrientation.name is interpolated into the launcher visibility key prefix
# "launcher_desktop__<name>__".
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation {
    <fields>;
}
# LauncherCellOrigin.name is stored in the launcher_cells.origin column, so a remap makes every
# automatically added shortcut read back as USER and stop being removed with its app.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.launcher.LauncherCellOrigin {
    <fields>;
}
# StatsKey.name and StatsMediaType.name are lowercased into every counter key that
# StatsAggregateDataStore writes, so a remap orphans the whole accumulated statistics set.
-keepclassmembernames enum com.sza.fastmediasorter.domain.stats.StatsKey {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.stats.StatsMediaType {
    <fields>;
}
# ControlSection.name is written to SharedPreferences as the last opened playback section and read
# back by matching `it.name`. Nested, which is the shape S2364 made expressible at all.
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.PlaybackControlDialogFragment$ControlSection {
    <fields>;
}
# S2454: durable enums where serialization, persistence or decoding spans across file/layer
# boundaries (Streams session/settings DataStore, launcher/gesture stores, Room repositories,
# transferable account JSON codecs, device profile presets, camera/calculator/player settings).
-keepclassmembernames enum com.sza.fastmediasorter.core.memory.MemoryCheckpoint {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.core.memory.MemoryScenario {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.core.util.MemoryTier {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.data.model.DetectionConfidence {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.data.model.DeviceProfileSource {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.game.GameBoardValidationError {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.game.GameCell {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.game.GameDifficulty {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.game.GameDirection {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.game.GameEnemyType {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.game.GameMoveRejectReason {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.game.GameStatus {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.identity.IdentityFailureReason {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.identity.transfer.TransferableSignInRecord$Kind {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.AppLaunchPanelTileType {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.FileOperationType {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.launcher.InstalledAppSortOrder {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.launcher.LauncherContactAction {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.launcher.LauncherGeographicAction {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.launcher.LauncherResourceMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.LauncherDesktopSwipeDirection {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.MetadataState {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.networkmonitor.GnssConstellation {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.networkmonitor.NetworkMeasurementKind {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ResourceEditorMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ResourceProfile {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ScheduledOpType {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ScreenshotGestureAction {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ScreenshotGestureDirection {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ScreenshotGestureZone {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.StereoMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.StreamDefaultSort {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.StreamMediaTypeFilter {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.StreamsCatalogRefreshPolicy {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.StreamTrackLanguage {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.TimeFilter {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.models.TranslationFontFamily {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.models.TranslationFontSize {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.stats.StatsCategory {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.usecase.StreamOffloadUseCase$SourceProtocol {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.calculator.helpers.CalculatorKeypadMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.cameracapture.model.CameraCaptureMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.cameracapture.model.CameraScenario {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.cameracapture.model.PhotoProfile {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.common.input.UiSurface {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.delivery.DeliveryPromptOutcome {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.icon.ResourceIconSet {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.main.ResourceTab {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.networkmonitor.NetworkMonitorSection {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.helpers.EpubStyleManager$ReaderTheme {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.helpers.PdfColorConversion$PdfColorMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.helpers.TextReaderTheme {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.PlaybackControlDialogFragment$StereoFamily {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.print.PrintDispatchActivity$PrintMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.streams.StreamsViewModel$MediaKindFilter {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.widget.networkmonitor.NetworkMonitorIndicator {
    <fields>;
}
# StreamMarksAccountStore writes both names into its stored account and last-outcome records and reads
# them back by name, so a remap drops the sync accounts and their last result after an update.
-keepclassmembernames enum com.sza.fastmediasorter.data.streams.StreamMarksAccountKind {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.streams.marks.MarksFailure {
    <fields>;
}
# S2569: two enums that shipped without a rule, both restoring a persisted value by matching a
# stored string against a constant name and both degrading to a default instead of throwing - so an
# R8 rename resets the user's choice silently. BrowseSwipeAction arrived with S2533 (Browse row
# swipe actions, SharedPreferences), PowerSavingTrigger with S2536 (battery power-saving mode,
# AppSettings). The AppSettings field rule above pins the FIELD name `powerSavingTrigger`, never the
# constants of the enum that field holds - those are static fields of a different class.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.BrowseSwipeAction {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.PowerSavingTrigger {
    <fields>;
}
# S2716: the measurement system, restored the same way - a stored constant name matched against the
# entries, degrading to METRIC, so a rename would silently return an imperial user to Celsius.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.UnitSystem {
    <fields>;
}
# S2840: the transfer kind stamps the file it travels in. ExportPinnedStreamsUseCase writes
# `TransferDataKind.PINNED_STREAMS.name` into the payload's `kind` field, and ApplyTransferPayloadUseCase
# compares the stamp it reads against `kind.name`, refusing the file when the two differ. The file is
# read by another device and another build, so a rename here makes an export unreadable by its own
# importer - reported as an incompatible file rather than as a mismatch.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.transfer.TransferDataKind {
    <fields>;
}
# S2840: the two enums the watch-to-phone cast request carries. Gson writes an enum constant by the
# constant's own name, never by the field's, so the @SerializedName annotations WearCastRequest already
# carries on `origin` and `mediaType` pin the field names and leave these constants exposed. A rule
# rather than annotations on the constants: WearCastPayload.kt is mirrored verbatim in the wear module
# and held there by assert-wear-wire-vocabulary-parity, and a rule in this file touches neither copy.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.WearCastOrigin {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.WearCastMediaType {
    <fields>;
}
# S2840: the answer side of the same wire. WearCastAck carries `outcome` back to the watch, and the watch
# reads that constant by name to tell a cast that started from one that was refused - the two produce
# opposite screens. Reached only once the gate could resolve `gson.toJson(ack)`, which it could not while
# its identifier walk read `val ack = if (..)` as a constructor call.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.WearCastOutcome {
    <fields>;
}
# S3076: the focused tourist tile survives process death by name - TouristInfoViewModel writes
# `tileType.name` into SavedStateHandle under "tourist_focused_tile" and restores it with
# `TouristTileType.valueOf`, degrading to SPEED when the name does not resolve. A rename would
# silently return every user to the speed tile instead of the one they left open.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.tourist.TouristTileType {
    <fields>;
}
# S3283: the SOS mode is persisted by member name on three independent paths, and every one of them
# degrades to a default rather than throwing. ProgramsSettingsStore writes `sosMode.name` into DataStore
# and restores it with `fromNameOrDefault`; BackupSettingsGroupMapper stamps the same name into a backup
# file another build will read; and the watch command carries that name as the whole Data Layer payload,
# decoded on the other side by the wear module's own SosMode - which has its own rule in wear's file,
# because one module is one R8 run.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.sos.SosMode {
    <fields>;
}
# S3759: durable enum constants persisted in preferences/state or serialized over wire/bundles
-keepclassmembernames enum com.sza.fastmediasorter.broadcast.BroadcastMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.SftpServerAuthMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.WearFaceSlotOption {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.common.support.DocsHelpFallbackDialogFragment$Reason {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.resourceeditor.ResourceEditorWarning {
    <fields>;
}

# These names are restored from saved state after a minified app update.
-keepclassmembernames enum com.sza.fastmediasorter.ui.settings.helpers.LocalFolderReceiver {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.widget.CameraQuickCaptureLaunchManager$Stage {
    <fields>;
}
# S4043: add keep rule for SzaResourcesImporter.Outcome enum flagged by assert-enum-persistence-contract.
# The enum is private to SzaResourcesImporter and used only internally, but the gate's identifier
# resolution on generic enumOrDefault<T> usage reads this enum as a candidate. The rule is added to
# satisfy the gate rather than because the enum is actually persisted across updates.
-keepclassmembernames enum com.sza.fastmediasorter.ui.settings.helpers.SzaResourcesImporter$Outcome {
    <fields>;
}
# S4178: two enums flagged by assert-enum-persistence-contract during S4170 validation.
# ElevationSource is written to DataStore as .name by TouristTripRepositoryImpl and restored
# by matching the stored string, so an R8 rename silently drops a trip's elevation origin.
# MediaExchangePortalLinks$Page is credited by the gate's .name receiver resolution; the rule
# satisfies the contract rather than a durable store.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.tourist.ElevationSource {
    <fields>;
}
# FMSAND-5665: the saved-spot store and the watch sync payload carry these enums by name; a rename
# would make every stored spot unreadable after an update.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeSource {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeReference {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.tourist.SpotOrigin {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.common.support.MediaExchangePortalLinks$Page {
    <fields>;
}
# S4297: two enums flagged by assert-enum-persistence-contract as red on the whole tree.
# ExchangeGrant.Kind.name is stamped by ExchangeGrantRepository into the grant properties file
# (F_KIND) and restored by matching the stored string, so an R8 rename makes a grant written by
# an earlier build read back as null. ScheduledRunOutcome.name is one column of the scheduled-run
# journal line written by ScheduledRunJournalRepositoryImpl and restored the same way, so a rename
# silently drops the run's outcome instead of throwing.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ExchangeGrant$Kind {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ScheduledRunOutcome {
    <fields>;
}
# ScheduledRunReason.name is the reason column of the same scheduled-run journal line and is restored
# by ScheduledRunReason.fromName, so a rename silently drops the skip reason of every stored run.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ScheduledRunReason {
    <fields>;
}
# S4451: E2eOpenFailure.name is the reason text of the joint run's failed-<reason> outcome
# (ExchangeSealedContentOpener.outcomeOf / failureOutcome), kept in memory to log a change once and
# written to the log by ExchangeBroadcastDiagnostics. Nothing persists it; the rule keeps the log
# reason readable after R8 and satisfies the gate's .name receiver resolution.
-keepclassmembernames enum com.sza.fastmediasorter.data.security.e2e.E2eOpenFailure {
    <fields>;
}

# S4554: TicketOutboxState.name is the state field of every staged ticket packet's entry JSON and is
# restored by TicketOutboxStore through valueOf, so a rename strands every queued ticket.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState {
    <fields>;
}
# TicketOrigin.name is the origin field of the same entry JSON, restored by TicketOutboxStore through
# valueOf, so a rename turns every queued feedback packet into a ticket.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ticket.TicketOrigin {
    <fields>;
}
# StreamFailureReason.name crosses a Bundle (StreamPlaybackFailureReader.args) and is read back by
# StreamFailureReason.fromName; the dialog's saved arguments outlive the process.
-keepclassmembernames enum com.sza.fastmediasorter.core.playback.resilience.StreamFailureReason {
    <fields>;
}
# ResourceCategory.name builds the wear resource screen's section key, which the section store keeps
# across updates, so a rename collapses every section the user expanded.
-keepclassmembernames enum com.sza.fastmediasorter.ui.wearresources.ResourceCategory {
    <fields>;
}
# RemoteTransport.name is the transport field of RemoteSentCommandStore's JSON and is read back by name,
# so a rename drops the transport of every sent command the phone still lists.
-keepclassmembernames enum com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport {
    <fields>;
}
# AddResourceFormRestoreManager.Section.name is stored in the Add Resource form's saved state and read
# back by name after process death, which can span an app update.
-keepclassmembernames enum com.sza.fastmediasorter.ui.addresource.helpers.AddResourceFormRestoreManager$Section {
    <fields>;
}
# These three reach diagnostic logs by name; pinned so a release log names the reason or source itself.
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.helpers.VideoPlaybackErrorReason {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.data.link.HtmlMediaCandidate$Source {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.VideoPosterExtractor$Source {
    <fields>;
}
# FMSAND-5714: auto-sort rules, clip kinds and the hike source are persisted by member name.
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.autosort.AutoSortAction {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.autosort.AutoSortNameMatchMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.autosort.AutoSortSubfolderMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.ClipMediaKind {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.domain.model.tourist.TouristHikeSource {
    <fields>;
}
# FMSAND-5988: DrawSaveMode and WriteConsentKind round-trip through a Bundle by member name in
# ImageWriteConsentManager (toBundle / toPendingWriteConsent) and can outlive process death across
# an app update.
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.helpers.DrawSaveMode {
    <fields>;
}
-keepclassmembernames enum com.sza.fastmediasorter.ui.player.helpers.WriteConsentKind {
    <fields>;
}
# FMSAND-5988: StreamSyncErrorKind is in-memory UI state in StreamsViewModel.kt, credited by
# assert-enum-persistence-contract because that file also matches SortMode/MediaKindFilter/
# DisplayMode by `values().firstOrNull { it.name == this }`. Rule satisfies the contract.
-keepclassmembernames enum com.sza.fastmediasorter.ui.streams.StreamSyncErrorKind {
    <fields>;
}
