package one.meshcore.buildlogic

import org.gradle.api.file.Directory
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.CommandLineArgumentProvider

class RelocatableDirArgProvider(
    @get:Input val propertyName: String,
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) val directory: Directory,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> =
        listOf("-D$propertyName=${directory.asFile.absolutePath}")
}
