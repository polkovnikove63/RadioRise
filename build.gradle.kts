// Radio Rise — корневой build-файл.
// Built-in Kotlin AGP 9.5: плагин org.jetbrains.kotlin.android НЕ применяется (см. docs/DEPENDENCIES.md).
plugins {
    alias(libs.plugins.android.application) apply false
    // Версии compose/serialization-плагинов совпадают со встроенным KGP 2.2.10 (AGP 9.0–9.5),
    // чтобы Gradle выровнял KGP на одну версию.
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}
