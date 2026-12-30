plugins { id("com.android.library") }

// Compile-time shapes of hidden platform classes. They are never packaged: the real ones come from the phone.
android {
    namespace = "pl.czekoloczek.lepszasiec.stubs"
    compileSdk = 36
    defaultConfig { minSdk = 33 }
}
