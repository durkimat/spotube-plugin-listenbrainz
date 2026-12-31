import org.spotube.PluginAbility
import org.spotube.PluginCapability
import org.jetbrains.kotlin.gradle.targets.js.yarn.YarnPlugin
import org.jetbrains.kotlin.gradle.targets.js.yarn.YarnRootExtension

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlinx.serialization)
    alias(libs.plugins.zipline.gradle.plugin)
    alias(libs.plugins.spotubeGradle)
}

spotubePlugin {
    name = "MusicBrainz + ListenBrainz"
    version = "1.2.0"
    apiVersion = "0.1.0"
    description = "Search MusicBrainz, and keep your listens, loved songs and mixes on ListenBrainz."
    author = "durkimat"
    capabilities = listOf(
        PluginCapability.NETWORK_REQUESTS,
        PluginCapability.PERSISTENT_STORAGE,
        PluginCapability.WEBVIEW,
    )
    abilities = listOf(
        PluginAbility.METADATA,
        PluginAbility.SCROBBLE,
    )
    // The WebView only shows the plugin's own login page (navigateToHTML) and never reads cookies.
    cookieDomains = emptyList()
    license = "AGPL-3.0-or-later"
    contact = ""
    repository = "https://github.com/durkimat/spotube-plugin-listenbrainz"
    bugs = "https://github.com/durkimat/spotube-plugin-listenbrainz/issues"
}

kotlin {
    applyDefaultHierarchyTemplate()

    js {
        browser()
        binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            api(libs.zipline.core)
            implementation(libs.spotube.plugin.interfaces)
            implementation(libs.semver)
        }
    }
}

zipline {
    mainFunction.set("org.spotube.brainz.main")
}

plugins.withType<YarnPlugin> {
    the<YarnRootExtension>().yarnLockAutoReplace = true
}
