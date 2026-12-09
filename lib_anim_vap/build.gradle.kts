plugins {
    alias(libs.plugins.android.library)
    id("maven-publish")
}

android {
    namespace = "com.tencent.qgame.animplayer"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    // 公共 API（VapManager、AnimView.load 回调等）暴露了 base 的类型，需以 api 传递
    api(project(":lib_anim_base"))
}

// 发布配置：坐标统一取自 gradle.properties（JitPack 多模块约定 group = com.github.用户名.仓库名）
afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                groupId = property("GROUP") as String
                // 模块目录已改名为 lib_anim_vap，固定 artifactId 保持发布坐标不变
                artifactId = "lib_vap"
                version = property("VERSION_NAME") as String
                from(components["release"])
            }
        }
    }
}
