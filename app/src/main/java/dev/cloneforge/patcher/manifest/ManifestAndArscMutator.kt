package dev.cloneforge.patcher.manifest

import com.reandroid.apk.ApkModule
import com.reandroid.archive.BlockInputSource
import com.reandroid.archive.ByteInputSource
import com.reandroid.archive.InputSource
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import com.reandroid.arsc.chunk.xml.ResXmlDocument
import com.reandroid.arsc.chunk.xml.ResXmlElement
import com.reandroid.arsc.value.ValueType
import com.reandroid.utils.collection.CollectionUtil
import java.io.File
import java.io.IOException
import android.util.Log

/**
 * Mutation result of the base APK (spec 3.1).
 */
data class MutationResult(
    val originalPackage: String,
    val mutatedPackage: String,
    val originalApplicationClass: String?,
    val originalAppComponentFactory: String?,
    val authorityMap: Map<String, String>,
    val permissionMap: Map<String, String>,
    val accountTypeMap: Map<String, String> = emptyMap(),
    val originalLauncherActivity: String? = null,
    val originalApplicationThemeId: Int? = null
)

/**
 * Binary Android manifest mutation engine for Fuku's first-generation APK cloner.
 *
 * Implemented against the real ARSCLib V1.4.0 API:
 *  - ApkModule.loadApkFile(File), getAndroidManifest(), writeApk(File)
 *  - AndroidManifestBlock.getManifestElement()/setPackageName()
 *  - ResXmlElement.searchAttributeByName/ByResourceId,
 *    getOrCreateAndroidAttribute, newElement, removeAttributesWithId,
 *    removeAttributeIf, getElements(name), getElements(), equalsName()
 *  - ValueItem.setValueAsString / setValueAsBoolean / getValueType
 *  - TableBlock.getResource(id) -> ResourceEntry -> Entry.getResValue()
 */
/*
 * Derived from the manifest mutation implementation in CloniX.
 * See THIRD_PARTY_NOTICES.md for attribution and GPL-3.0 details.
 * Fuku excludes runtime payload injection and identity hooks.
 */
class ManifestAndArscMutator {

    companion object {
        private const val LOG_TAG = "FukuClone"
        private const val ATTR_NAME = 0x01010003
        private const val ATTR_PERMISSION = 0x01010006
        private const val ATTR_READ_PERMISSION = 0x01010007
        private const val ATTR_WRITE_PERMISSION = 0x01010008
        private const val ATTR_SHARED_USER_ID = 0x0101000b
        private const val ATTR_PROCESS = 0x01010011
        private const val ATTR_TASK_AFFINITY = 0x01010012
        private const val ATTR_LABEL = 0x01010001
        private const val ATTR_ICON = 0x01010002
        private const val ATTR_ROUND_ICON = 0x0101052c
        private const val ATTR_AUTHORITIES = 0x01010018
        private const val ATTR_EXPORTED = 0x01010010
        private const val ATTR_TARGET_ACTIVITY = 0x01010202
        private const val ATTR_APP_COMPONENT_FACTORY = 0x0101057a
        private const val ATTR_EXTRACT_NATIVE_LIBS = 0x010104ea
        private const val ATTR_ACCOUNT_TYPE = 0x0101028f
        private const val ATTR_CONTENT_AUTHORITY = 0x01010290
        private const val ATTR_SEARCH_SUGGEST_AUTHORITY = 0x010101d6
        private const val ATTR_SCREEN_ORIENTATION = 0x0101001e
        private const val ATTR_RESIZEABLE_ACTIVITY = 0x010104f6
        private const val ATTR_THEME = 0x01010000
        private const val ATTR_META_RESOURCE = 0x01010025
        private const val ATTR_META_VALUE = 0x01010024
        private const val ATTR_META_NAME = 0x01010003
        private const val ATTR_INIT_ORDER = 0x0101001a
        private const val FLOATING_PROVIDER = "com.fuku.floating.FloatingInitProvider"
        private const val ORIGINAL_THEME_META = "com.fuku.floating.ORIGINAL_THEME"
        private const val MULTIPLE_RESUMED_ACTIVITIES_META = "android.allow_multiple_resumed_activities"

        private const val TAG_APPLICATION = "application"
        private const val TAG_PROVIDER = "provider"
        private const val TAG_PERMISSION = "permission"
        private const val TAG_PERMISSION_GROUP = "permission-group"
        private const val TAG_PERMISSION_TREE = "permission-tree"
        private const val TAG_USES_PERMISSION = "uses-permission"
        private const val TAG_USES_PERMISSION_SDK_23 = "uses-permission-sdk-23"
        private const val TAG_ACCOUNT_AUTHENTICATOR = "account-authenticator"
        private const val TAG_SYNC_ADAPTER = "sync-adapter"
        private const val TAG_SEARCHABLE = "searchable"

        private const val NAME_SHARED_USER_ID = "sharedUserId"
        private const val NAME_SHARED_USER_LABEL = "sharedUserLabel"
        private const val NAME_SHARED_USER_MAX_SDK_VERSION = "sharedUserMaxSdkVersion"
        private const val NAME_ACCOUNT_TYPE = "accountType"
        private const val NAME_CONTENT_AUTHORITY = "contentAuthority"
        private const val NAME_SEARCH_SUGGEST_AUTHORITY = "searchSuggestAuthority"

        private const val COMPONENT_TAGS = "activity.service.receiver.provider."
        private val COMPONENT_TAG_LIST =
            listOf("activity", "activity-alias", "service", "receiver", "provider")
    }

    /**
     * Applies the complete mutation matrix of spec 3.1 to [baseApkFile] and rewrites
     * it in place (write goes through a temp file so lazy source reads stay intact).
     */
    fun mutateBaseApk(
        baseApkFile: File,
        origPkg: String,
        clonePkg: String,
        cloneSuffix: String, // e.g., "cf001"
        customAppLabel: String,
        forceLandscape: Boolean = false,
        floatingDialogThemeId: Int?,
        launcherIconBytesByDensity: Map<String, ByteArray>? = null,
        adaptiveForegroundBytesByDensity: Map<String, ByteArray>? = null
    ): MutationResult {
        Log.d(LOG_TAG, "Mutating base APK manifest: $baseApkFile")
        try {
        val apkModule = ApkModule.loadApkFile(baseApkFile)
        // Our mutations do not need resource resolution against the Android
        // framework tables; skipping them avoids a heavy one-time load.
        apkModule.setLoadDefaultFramework(false)
        val manifest = apkModule.getAndroidManifest()
            ?: throw IOException("APK has no AndroidManifest.xml: $baseApkFile")
        val rootManifest: ResXmlElement = requireManifestElement(manifest)

        val authorityMap = linkedMapOf<String, String>()
        val permissionMap = linkedMapOf<String, String>()
        val accountTypeMap = linkedMapOf<String, String>()

        // 1. Strip sharedUserId / sharedUserLabel / sharedUserMaxSdkVersion from <manifest>.
        // Leaving sharedUserId causes INSTALL_FAILED_SHARED_USER_INCOMPATIBLE.
        rootManifest.removeAttributesWithId(ATTR_SHARED_USER_ID)
        rootManifest.removeAttributeIf { attr ->
            val n = attr.getName()
            n == NAME_SHARED_USER_ID || n == NAME_SHARED_USER_LABEL || n == NAME_SHARED_USER_MAX_SDK_VERSION
        }

        // 2. Rewrite <manifest package="...">.
        manifest.setPackageName(clonePkg)

        // 3. First pass on <permission>, <permission-group>, <permission-tree>
        //    and build the permission map.
        for (tagName in listOf(TAG_PERMISSION, TAG_PERMISSION_GROUP, TAG_PERMISSION_TREE)) {
            val elements = CollectionUtil.toList(rootManifest.getElements(tagName))
            for (el in elements) {
                val nameAttr = el.searchAttributeByResourceId(ATTR_NAME)
                val oldPerm = nameAttr?.getValueAsString()
                if (!oldPerm.isNullOrBlank()) {
                    val newPerm = "$oldPerm.$cloneSuffix"
                    permissionMap[oldPerm] = newPerm
                    nameAttr.setValueAsString(newPerm)
                }
            }
        }

        // 4. Rewrite <uses-permission> and <uses-permission-sdk-23>.
        for (tagName in listOf(TAG_USES_PERMISSION, TAG_USES_PERMISSION_SDK_23)) {
            val elements = CollectionUtil.toList(rootManifest.getElements(tagName))
            for (el in elements) {
                val nameAttr = el.searchAttributeByResourceId(ATTR_NAME)
                val permVal = nameAttr?.getValueAsString()
                if (!permVal.isNullOrBlank()) {
                    val mapped = permissionMap[permVal]
                        ?: if (permVal.startsWith("$origPkg.")) "$permVal.$cloneSuffix" else null
                    if (mapped != null) {
                        nameAttr.setValueAsString(mapped)
                    }
                }
            }
        }

        // The injected minimize bubble uses a system overlay and moves the clone task to the back.
        if (floatingDialogThemeId != null) {
            addUsesPermission(rootManifest, "android.permission.SYSTEM_ALERT_WINDOW")
            addUsesPermission(rootManifest, "android.permission.REORDER_TASKS")
        }

        // 5. Mutate <application>.
        val appElement = CollectionUtil.toList(rootManifest.getElements(TAG_APPLICATION))
            .firstOrNull() ?: throw IOException("Missing <application> element in $baseApkFile")

        // Android 9 (API 28) requires this opt-in for multiple simultaneously resumed activities.
        // Android 10+ supports multi-resume by default. Keep this metadata limited to floating clones.
        if (floatingDialogThemeId != null) {
            addApplicationBooleanMetaData(appElement, MULTIPLE_RESUMED_ACTIVITIES_META, true)
        }

        // Allow Android native multi-window on devices that support it. This does not force freeform mode.
        appElement.getOrCreateAndroidAttribute("resizeableActivity", ATTR_RESIZEABLE_ACTIVITY)
            .setValueAsBoolean(true)

        // Do NOT force extractNativeLibs to false. If an app contains compressed .so files
        // (e.g. Telegram, Forkgram), forcing extractNativeLibs=false causes Android PackageInstaller
        // to fail with INSTALL_FAILED_INVALID_APK: Failed to extract native libraries, res=-2.

        val originalApplicationThemeId = appElement.searchAttributeByResourceId(ATTR_THEME)
            ?.takeIf { it.getValueType().isReference() }
            ?.getData()
            ?.takeIf { it != 0 }

        // Capture & replace application@android:name.
        val appNameAttr = appElement.searchAttributeByResourceId(ATTR_NAME)
        val rawOrigAppClass = appNameAttr?.getValueAsString()
        val expandedOrigAppClass = rawOrigAppClass?.let { expandClassName(origPkg, it) }

        // Preserve the source Application and AppComponentFactory; the clone launcher shim is a separate Activity.
        val factoryAttr = appElement.searchAttributeByResourceId(ATTR_APP_COMPONENT_FACTORY)
        val rawOrigFactory = factoryAttr?.getValueAsString()
        val expandedOrigFactory = rawOrigFactory?.let { expandClassName(origPkg, it) }

        mutateProcessAndAffinity(appElement, origPkg, clonePkg)
        mutateComponentPermissions(appElement, origPkg, cloneSuffix, permissionMap)

        // 6. Traverse all component elements inside <application>.
        var originalLauncherActivity: String? = null
        var launcherFound = false
        for (comp in collectComponents(appElement)) {
            ensureExplicitExportedForIntentFilters(comp)
            if (comp.equalsName("activity") || comp.equalsName("activity-alias")) {
                comp.getOrCreateAndroidAttribute("resizeableActivity", ATTR_RESIZEABLE_ACTIVITY)
                    .setValueAsBoolean(true)
                floatingDialogThemeId?.let { patchFloatingTheme(comp, originalApplicationThemeId, it) }
            }
            if (forceLandscape && comp.equalsName("activity")) {
                comp.getOrCreateAndroidAttribute("screenOrientation", ATTR_SCREEN_ORIENTATION)
                    .apply {
                        setValueType(ValueType.DEC)
                        setData(0)
                    }
            }

            val compNameAttr = comp.searchAttributeByResourceId(ATTR_NAME)
            val compName = compNameAttr?.getValueAsString()
            val expandedName = compName?.takeIf { it.isNotBlank() }?.let { expandClassName(origPkg, it) }
            if (!compName.isNullOrBlank()) compNameAttr?.setValueAsString(expandedName)

            if (comp.equalsName("activity-alias")) {
                val targetAttr = comp.searchAttributeByResourceId(ATTR_TARGET_ACTIVITY)
                val targetVal = targetAttr?.getValueAsString()
                if (!targetVal.isNullOrBlank()) {
                    val expandedTarget = expandClassName(origPkg, targetVal)
                    targetAttr.setValueAsString(expandedTarget)
                    if (isLauncherComponent(comp) && originalLauncherActivity == null) {
                        originalLauncherActivity = expandedTarget
                        launcherFound = true
                    }
                }
            } else if (comp.equalsName("activity") && isLauncherComponent(comp)) {
                if (originalLauncherActivity == null) originalLauncherActivity = expandedName
                launcherFound = true
            }

            if (comp.equalsName(TAG_PROVIDER)) {
                val authAttr = comp.searchAttributeByResourceId(ATTR_AUTHORITIES)
                val rawAuths = authAttr?.getValueAsString()
                if (!rawAuths.isNullOrBlank()) {
                    val mutatedAuths = rawAuths.split(";")
                        .filter { it.isNotBlank() }
                        .joinToString(";") { singleAuth ->
                            val trimmed = singleAuth.trim()
                            val newAuth = "$trimmed.$cloneSuffix"
                            authorityMap[trimmed] = newAuth
                            newAuth
                        }
                    authAttr.setValueAsString(mutatedAuths)
                }
            }
            mutateProcessAndAffinity(comp, origPkg, clonePkg)
            mutateComponentPermissions(comp, origPkg, cloneSuffix, permissionMap)
        }

        // Keep the original MAIN/LAUNCHER activity or activity-alias intact.
        if (!launcherFound || originalLauncherActivity == null) {
            throw IOException("No supported MAIN/LAUNCHER activity or activity-alias was found.")
        }

        // Register the clone-owned window runtime before the app's first Activity starts.
        if (floatingDialogThemeId != null) addFloatingBootstrapProvider(appElement, clonePkg)

        // 8. Patch the clone's launcher icon before signing. The manifest resource IDs
        // remain intact; their resource-table file values point to the clone-owned PNG.
        launcherIconBytesByDensity?.let {
            patchLauncherIconResources(
                apkModule,
                manifest,
                appElement,
                it,
                adaptiveForegroundBytesByDensity.orEmpty()
            )
        }

        // 9. Patch application and original launcher labels.
        patchApplicationAndLauncherLabels(appElement, customAppLabel)

        // 9. Mutate account-authenticator, sync-adapter, and searchable XML resources (spec §8).
        mutateResXmlFiles(apkModule, origPkg, cloneSuffix, authorityMap, accountTypeMap)

        writeApkSafe(apkModule, baseApkFile)

        return MutationResult(
            originalPackage = origPkg,
            mutatedPackage = clonePkg,
            originalApplicationClass = expandedOrigAppClass,
            originalAppComponentFactory = expandedOrigFactory,
            authorityMap = authorityMap,
            permissionMap = permissionMap,
            accountTypeMap = accountTypeMap,
            originalLauncherActivity = originalLauncherActivity,
            originalApplicationThemeId = originalApplicationThemeId
        )
        } catch (error: Throwable) {
            Log.e(LOG_TAG, "Base APK manifest mutation failed: ${baseApkFile.name}", error)
            throw error
        }
    }

    /**
     * Mutates a split APK's AndroidManifest.xml so its package attribute matches
     * base.apk (spec 3.2). The shared authority/permission maps from the base
     * pass keep expansion rules consistent when the split declares components.
     */
    fun mutateSplitApk(
        splitApkFile: File,
        origPkg: String,
        clonePkg: String,
        cloneSuffix: String,
        authorityMap: MutableMap<String, String> = linkedMapOf(),
        permissionMap: MutableMap<String, String> = linkedMapOf(),
        accountTypeMap: MutableMap<String, String> = linkedMapOf(),
        originalApplicationThemeId: Int? = null,
        floatingDialogThemeId: Int?
    ) {
        Log.d(LOG_TAG, "Mutating split APK manifest: $splitApkFile")
        try {
        val splitModule = ApkModule.loadApkFile(splitApkFile)
        splitModule.setLoadDefaultFramework(false)
        val manifest = splitModule.getAndroidManifest()
            ?: throw IOException("Split APK has no AndroidManifest.xml: $splitApkFile")
        val rootManifest = requireManifestElement(manifest)

        rootManifest.removeAttributesWithId(ATTR_SHARED_USER_ID)
        manifest.setPackageName(clonePkg)

        // Expand any relative component names if the feature split declares components.
        val appElement = CollectionUtil.toList(rootManifest.getElements(TAG_APPLICATION)).firstOrNull()
        if (appElement != null) {
            for (comp in collectComponents(appElement)) {
                ensureExplicitExportedForIntentFilters(comp)
                val nameAttr = comp.searchAttributeByResourceId(ATTR_NAME)
                val compName = nameAttr?.getValueAsString()
                if (!compName.isNullOrBlank()) {
                    nameAttr.setValueAsString(expandClassName(origPkg, compName))
                }
                if (comp.equalsName("activity") || comp.equalsName("activity-alias")) {
                    comp.getOrCreateAndroidAttribute("resizeableActivity", ATTR_RESIZEABLE_ACTIVITY)
                        .setValueAsBoolean(true)
                    floatingDialogThemeId?.let { patchFloatingTheme(comp, originalApplicationThemeId, it) }
                }
                if (comp.equalsName(TAG_PROVIDER)) {
                    val authAttr = comp.searchAttributeByResourceId(ATTR_AUTHORITIES)
                    val rawAuths = authAttr?.getValueAsString()
                    if (!rawAuths.isNullOrBlank()) {
                        val mutated = rawAuths.split(";")
                            .filter { it.isNotBlank() }
                            .joinToString(";") { single ->
                                val trimmed = single.trim()
                                val mapped = authorityMap[trimmed] ?: "$trimmed.$cloneSuffix"
                                authorityMap[trimmed] = mapped
                                mapped
                            }
                        authAttr.setValueAsString(mutated)
                    }
                }
                mutateComponentPermissions(comp, origPkg, cloneSuffix, permissionMap)
            }
        }

        mutateResXmlFiles(splitModule, origPkg, cloneSuffix, authorityMap, accountTypeMap)

        writeApkSafe(splitModule, splitApkFile)
        } catch (error: Throwable) {
            Log.e(LOG_TAG, "Split APK manifest mutation failed: ${splitApkFile.name}", error)
            throw error
        }
    }

    // --------------------------------------------------------------
    // Helpers
    // --------------------------------------------------------------


    private fun addUsesPermission(manifestElement: ResXmlElement, name: String) {
        val exists = CollectionUtil.toList(manifestElement.getElements(TAG_USES_PERMISSION))
            .any { it.searchAttributeByResourceId(ATTR_NAME)?.getValueAsString() == name }
        if (exists) return
        val element = manifestElement.newElement(TAG_USES_PERMISSION)
        element.getOrCreateAndroidAttribute("name", ATTR_NAME).setValueAsString(name)
    }

    private fun patchFloatingTheme(
        component: ResXmlElement,
        applicationThemeId: Int?,
        floatingDialogThemeId: Int
    ) {
        val existingTheme = component.searchAttributeByResourceId(ATTR_THEME)
        val originalThemeId = existingTheme
            ?.takeIf { it.getValueType().isReference() }
            ?.getData()
            ?.takeIf { it != 0 }
            ?: applicationThemeId

        if (originalThemeId != null && originalThemeId != 0) {
            val meta = CollectionUtil.toList(component.getElements("meta-data"))
                .firstOrNull { it.searchAttributeByResourceId(ATTR_META_NAME)?.getValueAsString() == ORIGINAL_THEME_META }
                ?: component.newElement("meta-data")
            meta.getOrCreateAndroidAttribute("name", ATTR_META_NAME)
                .setValueAsString(ORIGINAL_THEME_META)
            meta.getOrCreateAndroidAttribute("resource", ATTR_META_RESOURCE).apply {
                setValueType(ValueType.REFERENCE)
                setData(originalThemeId)
            }
        }

        component.getOrCreateAndroidAttribute("theme", ATTR_THEME).apply {
            setValueType(ValueType.REFERENCE)
            setData(floatingDialogThemeId)
        }
    }

    private fun addApplicationBooleanMetaData(
        appElement: ResXmlElement,
        name: String,
        value: Boolean
    ) {
        val meta = CollectionUtil.toList(appElement.getElements("meta-data"))
            .firstOrNull { it.searchAttributeByResourceId(ATTR_META_NAME)?.getValueAsString() == name }
            ?: appElement.newElement("meta-data")
        meta.getOrCreateAndroidAttribute("name", ATTR_META_NAME).setValueAsString(name)
        meta.getOrCreateAndroidAttribute("value", ATTR_META_VALUE).setValueAsBoolean(value)
    }

    private fun addFloatingBootstrapProvider(appElement: ResXmlElement, clonePkg: String) {
        val provider = CollectionUtil.toList(appElement.getElements(TAG_PROVIDER))
            .firstOrNull { it.searchAttributeByResourceId(ATTR_NAME)?.getValueAsString() == FLOATING_PROVIDER }
            ?: appElement.newElement(TAG_PROVIDER)
        provider.getOrCreateAndroidAttribute("name", ATTR_NAME).setValueAsString(FLOATING_PROVIDER)
        provider.getOrCreateAndroidAttribute("authorities", ATTR_AUTHORITIES)
            .setValueAsString("$clonePkg.fuku.floating.init")
        provider.getOrCreateAndroidAttribute("exported", ATTR_EXPORTED).setValueAsBoolean(false)
        provider.getOrCreateAndroidAttribute("initOrder", ATTR_INIT_ORDER).apply {
            setValueType(ValueType.DEC)
            setData(1000)
        }
    }

    private fun requireManifestElement(manifest: AndroidManifestBlock): ResXmlElement {
        return manifest.getManifestElement()
            ?: throw IOException("AndroidManifest.xml has no <manifest> root")
    }

    /**
     * Collects direct child elements of [parent] whose tag is a component tag.
     * The list is materialized first so later structural additions (meta-data
     * injection) never happen while the node iterator is live.
     */
    private fun collectComponents(parent: ResXmlElement): List<ResXmlElement> {
        val result = ArrayList<ResXmlElement>()
        val iterator = parent.getElements()
        while (iterator.hasNext()) {
            val child = iterator.next() ?: continue
            for (tag in COMPONENT_TAG_LIST) {
                if (child.equalsName(tag)) {
                    result.add(child)
                    break
                }
            }
        }
        return result
    }

    /**
     * Android 12+ rejects target-31+ APKs when a component with an intent filter
     * omits android:exported. Preserve the platform's historical defaults:
     * activities/services/receivers with filters are exported; providers are not.
     * Writing the value explicitly is also harmless for older target SDKs.
     */
    private fun ensureExplicitExportedForIntentFilters(component: ResXmlElement) {
        val hasIntentFilter = CollectionUtil.toList(component.getElements("intent-filter")).isNotEmpty()
        if (!hasIntentFilter || component.searchAttributeByResourceId(ATTR_EXPORTED) != null) return

        component.getOrCreateAndroidAttribute("exported", ATTR_EXPORTED)
            .setValueAsBoolean(!component.equalsName(TAG_PROVIDER))
    }

    private fun expandClassName(origPkg: String, rawName: String): String {
        return when {
            rawName.startsWith(".") -> origPkg + rawName
            !rawName.contains(".") -> "$origPkg.$rawName"
            else -> rawName
        }
    }

    private fun mutateProcessAndAffinity(el: ResXmlElement, origPkg: String, clonePkg: String) {
        val processAttr = el.searchAttributeByResourceId(ATTR_PROCESS)
        val procVal = processAttr?.getValueAsString()
        if (!procVal.isNullOrBlank() && procVal.startsWith(origPkg)) {
            processAttr.setValueAsString(procVal.replaceFirst(origPkg, clonePkg))
        }

        val affinityAttr = el.searchAttributeByResourceId(ATTR_TASK_AFFINITY)
        val affVal = affinityAttr?.getValueAsString()
        if (!affVal.isNullOrBlank() && affVal.startsWith(origPkg)) {
            affinityAttr.setValueAsString(affVal.replaceFirst(origPkg, clonePkg))
        }
    }

    private fun mutateComponentPermissions(
        el: ResXmlElement,
        origPkg: String,
        cloneSuffix: String,
        permissionMap: Map<String, String>
    ) {
        val permAttrIds = intArrayOf(ATTR_PERMISSION, ATTR_READ_PERMISSION, ATTR_WRITE_PERMISSION)
        for (attrId in permAttrIds) {
            val attr = el.searchAttributeByResourceId(attrId) ?: continue
            val valStr = attr.getValueAsString() ?: continue
            val mapped = permissionMap[valStr]
                ?: if (valStr.startsWith("$origPkg.")) "$valStr.$cloneSuffix" else null
            if (mapped != null) {
                attr.setValueAsString(mapped)
            }
        }
    }

    /**
     * Patches the app label directly on the <application> element and on any
     * launcher activities or activity-aliases in the AndroidManifest.xml.
     * This avoids parsing the multi-megabyte resources.arsc table into memory,
     * which prevents OutOfMemory / SIGABRT crashes on large apps (like Brave).
     */
    private fun patchLauncherIconResources(
        apkModule: ApkModule,
        manifest: AndroidManifestBlock,
        appElement: ResXmlElement,
        iconBytesByDensity: Map<String, ByteArray>,
        adaptiveForegroundBytesByDensity: Map<String, ByteArray>
    ) {
        val table = apkModule.getTableBlock()
            ?: throw IOException("The source APK has no resource table for its launcher icon.")

        val iconIds = linkedSetOf<Int>()
        manifest.getIconResourceId().takeIf { it != 0 }?.let(iconIds::add)
        manifest.getRoundIconResourceId().takeIf { it != 0 }?.let(iconIds::add)

        for (component in collectComponents(appElement)) {
            if (!isLauncherComponent(component)) continue
            for (attributeId in intArrayOf(ATTR_ICON, ATTR_ROUND_ICON)) {
                val attribute = component.searchAttributeByResourceId(attributeId) ?: continue
                if (attribute.getValueType().isReference() && attribute.getData() != 0) {
                    iconIds.add(attribute.getData())
                }
            }
        }

        if (iconIds.isEmpty()) {
            throw IOException("The source APK does not expose a replaceable launcher icon resource.")
        }

        val iconFiles = linkedMapOf<String, ByteArray>()
        var replacedEntries = 0
        for (resourceId in iconIds) {
            val resource = table.getResource(resourceId)
                ?: throw IOException("Could not resolve launcher icon resource 0x${resourceId.toString(16)}.")
            val resourceType = resource.getType().orEmpty()
                .takeIf { it == "drawable" || it == "mipmap" } ?: "mipmap"

            for (entry in resource) {
                val config = entry.getResConfig()
                val qualifier = config?.getQualifiers().orEmpty()
                val originalPath = entry.getValueAsString().orEmpty()

                // Adaptive icons and other XML drawables must retain their XML structure.
                // Replacing the XML resource with a bitmap destroys foreground/background layers.
                if (originalPath.endsWith(".xml", ignoreCase = true)) {
                    Log.w(LOG_TAG, "Preserving XML launcher icon entry: id=0x${resourceId.toString(16)}, config=$qualifier, path=$originalPath")
                    continue
                }

                val density = qualifier.split("-").firstOrNull { it in setOf(
                    "mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi"
                ) }
                val assetKey = density ?: "nodpi"
                val pixelSize = when (assetKey) {
                    "mdpi" -> 48
                    "hdpi" -> 72
                    "xhdpi" -> 96
                    "xxhdpi" -> 144
                    else -> 192
                }
                val folderQualifier = if (assetKey == "nodpi") "nodpi" else assetKey
                val extension = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) "webp" else "png"
                val iconPath = "res/${resourceType}-${folderQualifier}/fuku_clone_icon.$extension"
                val bytes = iconBytesByDensity[assetKey]
                    ?: throw IOException("Missing $assetKey launcher icon image.")
                entry.setValueAsString(iconPath)
                iconFiles[iconPath] = bytes
                replacedEntries++
                Log.d(LOG_TAG, "Launcher icon entry: id=0x${resourceId.toString(16)}, config=$qualifier, path=$iconPath, size=${pixelSize}px")
            }
        }

        if (replacedEntries == 0) {
            Log.w(LOG_TAG, "No bitmap launcher icon entries were replaced; XML/adaptive icons were preserved.")
        }
        val adaptiveFiles = linkedMapOf<String, ByteArray>()
        val zipMap = apkModule.zipEntryMap
        if (zipMap != null && adaptiveForegroundBytesByDensity.isNotEmpty()) {
            val xmlCandidates = ArrayList<InputSource>()
            for (zipEntry in zipMap) {
                val name = zipEntry.name ?: continue
                if (name.startsWith("res/") && name.endsWith(".xml")) {
                    xmlCandidates.add(zipEntry)
                }
            }
            var adaptiveEntriesReplaced = 0
            for (xmlEntry in xmlCandidates) {
                if (!ResXmlDocument.isResXmlBlock(xmlEntry)) continue
                val document = apkModule.loadResXmlDocument(xmlEntry) ?: continue
                val root = document.documentElement ?: continue
                if (!root.equalsName("adaptive-icon")) continue

                // The replacement foreground is now transparent artwork (F-only).
                // Keep the adaptive layer itself transparent so no original blue
                // or solid source-app background is drawn behind it.
                val background = CollectionUtil.toList(root.getElements("background")).firstOrNull()
                val backgroundDrawable = background?.searchAttributeByName("drawable")
                if (backgroundDrawable != null) {
                    backgroundDrawable.setValueType(ValueType.REFERENCE)
                    backgroundDrawable.setData(0x0106000d) // android.R.color.transparent
                    adaptiveEntriesReplaced++
                }

                // Keep the original adaptive-icon background. The foreground contains
                // the complete Fuku artwork, and retaining a solid source background
                // avoids transparent launcher padding around the clone icon.

                val foreground = CollectionUtil.toList(root.getElements("foreground")).firstOrNull()
                    ?: continue
                val drawableAttribute = foreground.searchAttributeByName("drawable") ?: continue
                if (!drawableAttribute.getValueType().isReference()) {
                    Log.w(LOG_TAG, "Adaptive icon foreground is not a resource reference: ${xmlEntry.name}")
                    continue
                }
                val foregroundId = drawableAttribute.getData()
                val foregroundResource = table.getResource(foregroundId)
                if (foregroundResource == null) {
                    Log.w(LOG_TAG, "Could not resolve adaptive foreground resource 0x${foregroundId.toString(16)} in ${xmlEntry.name}")
                    continue
                }
                val foregroundType = foregroundResource.getType().orEmpty()
                    .takeIf { it == "drawable" || it == "mipmap" } ?: "drawable"

                for (foregroundEntry in foregroundResource) {
                    val qualifier = foregroundEntry.getResConfig()?.getQualifiers().orEmpty()
                    val density = qualifier.split("-").firstOrNull {
                        it in setOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")
                    }
                    val assetKey = density ?: "nodpi"
                    val pixelSize = when (assetKey) {
                        "mdpi" -> 108
                        "hdpi" -> 162
                        "xhdpi" -> 216
                        "xxhdpi" -> 324
                        else -> 432
                    }
                    val folderQualifier = if (assetKey == "nodpi") "nodpi" else assetKey
                    val extension = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) "webp" else "png"
                    val iconPath = "res/${foregroundType}-${folderQualifier}/fuku_clone_adaptive_foreground.$extension"
                    val bytes = adaptiveForegroundBytesByDensity[assetKey]
                        ?: throw IOException("Missing $assetKey adaptive foreground image.")
                    foregroundEntry.setValueAsString(iconPath)
                    adaptiveFiles[iconPath] = bytes
                    adaptiveEntriesReplaced++
                    Log.d(
                        LOG_TAG,
                        "Adaptive foreground entry: id=0x${foregroundId.toString(16)}, config=$qualifier, path=$iconPath, size=${pixelSize}px"
                    )
                }

            }
            Log.d(LOG_TAG, "Replaced $adaptiveEntriesReplaced adaptive foreground/background entry/entries.")
        }

        iconFiles.forEach { (path, bytes) -> apkModule.add(ByteInputSource(bytes, path)) }
        adaptiveFiles.forEach { (path, bytes) -> apkModule.add(ByteInputSource(bytes, path)) }
        Log.d(LOG_TAG, "Replaced $replacedEntries bitmap launcher icon entry/entries with density-specific assets.")
    }

    private fun patchApplicationAndLauncherLabels(appElement: ResXmlElement, customLabel: String) {
        val appLabelAttr = appElement.getOrCreateAndroidAttribute("label", ATTR_LABEL)
        appLabelAttr.setValueAsString(customLabel)

        for (comp in collectComponents(appElement)) {
            if (isLauncherComponent(comp)) {
                val compLabelAttr = comp.searchAttributeByResourceId(ATTR_LABEL)
                if (compLabelAttr != null) {
                    compLabelAttr.setValueAsString(customLabel)
                }
            }
        }
    }

    private fun isLauncherComponent(element: ResXmlElement): Boolean {
        return CollectionUtil.toList(element.getElements("intent-filter"))
            .any { isLauncherIntentFilter(it) }
    }

    private fun isLauncherIntentFilter(intentFilter: ResXmlElement): Boolean {
        val hasMain = CollectionUtil.toList(intentFilter.getElements("action")).any { action ->
            action.searchAttributeByResourceId(ATTR_NAME)?.getValueAsString() == "android.intent.action.MAIN"
        }
        val hasLauncher = CollectionUtil.toList(intentFilter.getElements("category")).any { category ->
            category.searchAttributeByResourceId(ATTR_NAME)?.getValueAsString() == "android.intent.category.LAUNCHER"
        }
        return hasMain && hasLauncher
    }

    /**
     * Writes the module through a temp file next to [target] and swaps it in,
     * because lazily-loaded InputSources keep readers open on the target file.
     */
    private fun writeApkSafe(apkModule: ApkModule, target: File) {
        val dir = target.parentFile
            ?: throw IOException("Mutated APK path has no parent directory: $target")
        val tmp = File(dir, target.name + ".mut_tmp_" + System.nanoTime())
        try {
            apkModule.writeApk(tmp)
            if (target.exists() && !target.delete()) {
                throw IOException("Unable to replace mutated file: $target")
            }
            if (!tmp.renameTo(target)) {
                try {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                } catch (e: Exception) {
                    throw IOException("Unable to move or copy mutated APK into place: $target", e)
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /**
     * Scans and mutates system-bound XML resources under res/xml* (spec §8):
     *  - <account-authenticator>: rewrites android:accountType with cloneSuffix
     *  - <sync-adapter>: rewrites android:accountType and android:contentAuthority
     *  - <searchable>: rewrites android:searchSuggestAuthority
     *
     * Saves updated binary XML documents directly into the ApkModule's ZipEntryMap.
     */
    private fun mutateResXmlFiles(
        apkModule: ApkModule,
        origPkg: String,
        cloneSuffix: String,
        authorityMap: MutableMap<String, String>,
        accountTypeMap: MutableMap<String, String>
    ) {
        val zipMap = apkModule.zipEntryMap ?: return
        val candidates = ArrayList<InputSource>()
        for (entry in zipMap) {
            val name = entry.name ?: continue
            if (name.startsWith("res/") && name.endsWith(".xml") && name != "AndroidManifest.xml") {
                candidates.add(entry)
            }
        }

        for (entry in candidates) {
            try {
                if (!ResXmlDocument.isResXmlBlock(entry)) continue
                val doc = apkModule.loadResXmlDocument(entry) ?: continue
                val root = doc.documentElement ?: continue
                var modified = false

                val elementsToInspect = ArrayList<ResXmlElement>()
                elementsToInspect.add(root)
                val iter = root.recursiveElements()
                while (iter.hasNext()) {
                    val child = iter.next()
                    if (child is ResXmlElement) {
                        elementsToInspect.add(child)
                    }
                }

                for (el in elementsToInspect) {
                    if (el.equalsName(TAG_ACCOUNT_AUTHENTICATOR) || el.equalsName(TAG_SYNC_ADAPTER)) {
                        val typeAttr = el.searchAttributeByResourceId(ATTR_ACCOUNT_TYPE)
                            ?: el.searchAttributeByName(NAME_ACCOUNT_TYPE)
                        val oldType = typeAttr?.valueAsString
                        if (!oldType.isNullOrBlank()) {
                            val newType = if (oldType.contains(cloneSuffix)) oldType else "$oldType.$cloneSuffix"
                            accountTypeMap[oldType] = newType
                            typeAttr.setValueAsString(newType)
                            modified = true
                        }
                    }

                    if (el.equalsName(TAG_SYNC_ADAPTER)) {
                        val authAttr = el.searchAttributeByResourceId(ATTR_CONTENT_AUTHORITY)
                            ?: el.searchAttributeByName(NAME_CONTENT_AUTHORITY)
                        val oldAuth = authAttr?.valueAsString
                        if (!oldAuth.isNullOrBlank()) {
                            val newAuth = authorityMap[oldAuth]
                                ?: if (oldAuth.contains(cloneSuffix)) oldAuth else "$oldAuth.$cloneSuffix"
                            authorityMap[oldAuth] = newAuth
                            authAttr.setValueAsString(newAuth)
                            modified = true
                        }
                    }

                    if (el.equalsName(TAG_SEARCHABLE)) {
                        val authAttr = el.searchAttributeByResourceId(ATTR_SEARCH_SUGGEST_AUTHORITY)
                            ?: el.searchAttributeByName(NAME_SEARCH_SUGGEST_AUTHORITY)
                        val oldAuth = authAttr?.valueAsString
                        if (!oldAuth.isNullOrBlank()) {
                            val newAuth = authorityMap[oldAuth]
                                ?: if (oldAuth.contains(cloneSuffix)) oldAuth else "$oldAuth.$cloneSuffix"
                            authorityMap[oldAuth] = newAuth
                            authAttr.setValueAsString(newAuth)
                            modified = true
                        }
                    }
                }

                if (modified) {
                    zipMap.add(BlockInputSource(entry, doc))
                }
            } catch (_: Throwable) {
                // Defensive: skip any corrupted or non-standard res/xml entry
            }
        }
    }
}