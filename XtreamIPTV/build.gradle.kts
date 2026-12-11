version = 43

cloudstream {
    description = "Xtream Codes IPTV - çoklu hesap profilleri ve canlı TV"
    authors = listOf("neoncs3")
    status = 1
    tvTypes = listOf("Live")
    language = "tr"
}

android {
    buildFeatures {
        buildConfig = true
    }
}


dependencies {
    implementation("com.google.zxing:core:3.5.3")
}
