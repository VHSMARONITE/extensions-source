import io.github.keiyoushi.gradle.api.ContentWarning
 
plugins {
    alias(kei.plugins.extension)
}
 
keiyoushi {
    name = "Comic Book Plus"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"
 
    source {
        lang = "en"
        baseUrl = "https://comicbookplus.com"
    }
}
 
Claude finished the response
