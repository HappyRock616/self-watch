import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Properties

plugins { id("selfwatch.android.app") }

// The food database ships inside the app (app/fooddata.properties): no download on first use.
val foodData = Properties().apply { file("fooddata.properties").inputStream().use { load(it) } }

android {
    namespace = "app.selfwatch"
    defaultConfig {
        resValue("integer", "bundled_food_data_version", foodData.getProperty("data_version"))
    }
    // The packager unpacks the .gz asset and stores it as zip-compressed fooddata/foods.db (about 26 MB in
    // the APK); AssetBundledFoodDb opens that name.
}

/** Puts foods.db.gz into generated assets, downloading it once into a cache and checking its SHA-256. */
abstract class BundleFoodDbTask : DefaultTask() {
    @get:Input abstract val url: Property<String>

    @get:Input abstract val sha256: Property<String>

    @get:Internal abstract val cacheDir: DirectoryProperty

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun bundle() {
        val want = sha256.get().lowercase()
        val cached = cacheDir.get().file("foods-${want.take(16)}.db.gz").asFile
        if (!cached.isFile || sha(cached) != want) {
            cached.parentFile.mkdirs()
            val part = File(cached.path + ".part")
            logger.lifecycle("Downloading the food database for the app: ${url.get()}")
            var conn = URI(url.get()).toURL().openConnection() as HttpURLConnection
            var hops = 0
            while (conn.responseCode in 300..399 && hops++ < 5) {
                val next = conn.getHeaderField("Location")
                conn.disconnect()
                conn = URI(next).toURL().openConnection() as HttpURLConnection
            }
            check(conn.responseCode == 200) { "food database download: HTTP ${conn.responseCode}" }
            conn.inputStream.use { inp -> part.outputStream().use { inp.copyTo(it, 1 shl 16) } }
            val got = sha(part)
            if (got != want) {
                part.delete()
                throw GradleException(
                    "The published foods.db.gz has SHA-256 $got, app/fooddata.properties expects $want. " +
                        "Copy url, sha256 and data_version from foods-manifest-v2.json into app/fooddata.properties.",
                )
            }
            check(part.renameTo(cached) || (cached.delete() && part.renameTo(cached))) { "could not keep $cached" }
        }
        val out = outputDir.get().dir("fooddata").asFile
        out.deleteRecursively()
        out.mkdirs()
        cached.copyTo(File(out, "foods.db.gz"), overwrite = true)
    }

    private fun sha(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { inp ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

val bundleFoodDb = tasks.register<BundleFoodDbTask>("bundleFoodDb") {
    url.set(foodData.getProperty("url"))
    sha256.set(foodData.getProperty("sha256"))
    cacheDir.set(rootProject.layout.projectDirectory.dir(".fooddata-cache"))
    outputDir.set(layout.buildDirectory.dir("generated/fooddata/assets"))
}

// Unit tests also run against the release variant, but only the release checks (src/testRelease,
// package app.selfwatch.debug): the developer tools of debug builds must not reach release builds.
androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(bundleFoodDb, BundleFoodDbTask::outputDir)
    }
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
}
tasks.withType<Test>().configureEach {
    if (name == "testReleaseUnitTest") filter.includeTestsMatching("app.selfwatch.debug.*")
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-db"))
    implementation(project(":ui"))
    implementation(project(":service"))
    implementation(project(":food"))
    implementation(project(":interop"))
    implementation(project(":net"))
    implementation(project(":ble"))
    implementation(project(":garmin"))
    // Debug builds write small FIT workouts for the demo data (src/debug).
    debugImplementation(project(":fit"))
    implementation(libs.coroutines.android)
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.recyclerview)
    testImplementation(testFixtures(project(":core-model")))
    testImplementation(testFixtures(project(":core-db")))
    testImplementation(project(":fit"))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.coroutines.test)
}
