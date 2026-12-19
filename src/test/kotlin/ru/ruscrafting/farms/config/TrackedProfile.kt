package ru.ruscrafting.farms.config

import ru.arc.config.Config
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

// Config installs bundled defaults for missing files, even when called by inspect().
internal fun Path.requireProfileFiles(vararg names: String): Path = apply {
    for (name in names) {
        val file = resolve(name)
        if (!Files.isRegularFile(file)) throw NoSuchFileException(file.toString())
    }
}

internal fun Path.readProfileConfig(name: String): Config = Config(requireProfileFiles(name), name)
