plugins {
    kotlin("jvm")
}

dependencies {
    compileOnly("com.android.tools.lint:lint-api:32.5.3")
    compileOnly("com.android.tools.lint:lint-checks:32.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.android.tools.lint:lint-api:32.5.3")
    testImplementation("com.android.tools.lint:lint-tests:32.5.3")
}
