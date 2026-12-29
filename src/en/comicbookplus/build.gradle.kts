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

dependencies {
    // The archive reader the app ships for its local source
    compileOnly("me.zhanghai.android.libarchive:library:1.1.7")
}
