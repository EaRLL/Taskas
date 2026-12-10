plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "cafe.as.taskas"
    compileSdk = 35

    defaultConfig {
        applicationId = "cafe.as.taskas"
        minSdk = 26
        targetSdk = 35
        versionCode = 22
        versionName = "2.3.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Правила R8 лежат в src/main/keepRules/*.keep (подхватываются AGP
            // автоматически; файла proguard-rules.pro в репозитории нет).
            // Включать minify ТОЛЬКО после прогона чек-листа из
            // src/main/keepRules/rules.keep (Gson-сериализация протокола
            // Taskas Server).
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt")
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        viewBinding = true
    }

    packaging {
        resources {
            excludes += "META-INF/INDEX.LIST"
            // Рекомендуется также исключить другие часто конфликтующие файлы
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/LICENSE"
            excludes += "META-INF/LICENSE.txt"
            excludes += "META-INF/NOTICE"
            excludes += "META-INF/NOTICE.txt"
        }
    }
}

dependencies {
    // Все версии — из gradle/libs.versions.toml (единственный источник).
    // Локальное хранилище — обычный android.database.sqlite (SQLiteDatabase),
    // без Room и без шифрования. Сеть — только собственный сервер Taskas.

    // Базовые AndroidX
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)

    // Жизненный цикл
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.ktx)

    // Корутины
    implementation(libs.kotlinx.coroutines.android)

    // JSON (Gson): протокол sync.php (DTO ServerGson)
    implementation(libs.gson)

    // Биометрия (отпечаток пальца)
    implementation(libs.androidx.biometric)

    // Сеть: собственный сервер Taskas (OkHttp)
    implementation(libs.okhttp)

    // Периодические напоминания (WorkManager) и pull-to-refresh
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.swiperefreshlayout)

    // Локальная LLM (Gemma/Qwen .litertlm) для голосового помощника
    implementation(libs.litertlm.android)

    // UI-разметка тегов
    implementation(libs.flexbox)

    // Markdown (flexmark + расширения таблиц/чекбоксов/сносок)
    implementation(libs.flexmark)
    implementation(libs.flexmark.ext.tables)
    implementation(libs.flexmark.ext.gfm.tasklist)
    implementation(libs.flexmark.ext.footnotes)

    // QR-коды для обмена файлами: генерация + сканирование камерой
    implementation(libs.zxing.core)
    implementation(libs.zxing.android.embedded)

    // Тестирование
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
