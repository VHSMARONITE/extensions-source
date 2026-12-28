import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Comic Book Plus"
    versionCode = 0
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://comicbookplus.com"
    }
}
