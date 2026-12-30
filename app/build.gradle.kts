plugins { id("com.android.application") }

android {
    namespace = "pl.czekoloczek.lepszasiec"
    compileSdk = 36
    defaultConfig {
        applicationId = "pl.czekoloczek.lepszasiec"
        minSdk = 33
        targetSdk = 36
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "0.1.$versionCode"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { buildConfig = true }
    val store = System.getenv("KEYSTORE_FILE")
    signingConfigs {
        if (store != null) create("release") {
            storeFile = file(store)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "lepszasiec"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (store != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly(project(":stubs"))
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
