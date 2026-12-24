package one.meshcore.uitesting.resources

import java.io.File

fun loadComposeStringsXml(folder: String): String {
    val dir = requireNotNull(System.getProperty("mc1.androidResDir")) {
        "mc1.androidResDir system property is not set; the Gradle test task must supply it"
    }
    return File(dir, "$folder/strings.xml").readText()
}
