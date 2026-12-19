import com.android.build.api.dsl.ApplicationExtension

plugins {
    id("com.android.application")
}

configure<ApplicationExtension> {
    ndkVersion = "28.2.13676358"
    sourceSets.getByName("main").jniLibs.setSrcDirs(emptyList<String>())
    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
    }
    namespace = "io.github.neutronlyrichook"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        ndk.abiFilters.add("arm64-v8a")
        externalNativeBuild.cmake.arguments.add("-DANDROID_STL=c++_static")
        applicationId = "io.github.neutronlyrichook"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "0.2.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    implementation("io.github.proify.lyricon:provider:0.1.69")
    testImplementation("junit:junit:4.13.2")
}
