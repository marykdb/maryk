package io.maryk.app.data

import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

actual fun pickDirectory(title: String): String? {
    val osName = System.getProperty("os.name")?.lowercase() ?: ""
    if (osName.contains("mac")) {
        return showMacFileDialog(title, directories = true)
    }

    val chooser = JFileChooser().apply {
        dialogTitle = title
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        isAcceptAllFileFilterUsed = false
    }
    val result = chooser.showOpenDialog(null)
    if (result != JFileChooser.APPROVE_OPTION) return null
    return chooser.selectedFile?.absolutePath
}

actual fun pickFile(title: String, extensions: List<String>): String? {
    val osName = System.getProperty("os.name")?.lowercase() ?: ""
    val normalized = extensions.map { it.trim().trimStart('.').lowercase() }.filter { it.isNotEmpty() }
    if (osName.contains("mac")) {
        return showMacFileDialog(title, directories = false, extensions = normalized)
    }

    val chooser = JFileChooser().apply {
        dialogTitle = title
        if (normalized.isNotEmpty()) {
            fileFilter = FileNameExtensionFilter(
                normalized.joinToString(", ") { ".$it" },
                *normalized.toTypedArray(),
            )
        }
        isAcceptAllFileFilterUsed = true
    }
    val result = chooser.showOpenDialog(null)
    if (result != JFileChooser.APPROVE_OPTION) return null
    return chooser.selectedFile?.absolutePath
}

private fun showMacFileDialog(title: String, directories: Boolean, extensions: List<String> = emptyList()): String? {
    val property = "apple.awt.fileDialogForDirectories"
    val previous = System.setProperty(property, directories.toString())
    try {
        val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD)
        try {
            if (extensions.isNotEmpty()) {
                dialog.setFilenameFilter { _, name ->
                    extensions.any { name.lowercase().endsWith(".$it") }
                }
            }
            dialog.isVisible = true
            val directory = dialog.directory ?: return null
            val file = dialog.file ?: return null
            return File(directory, file).path
        } finally {
            dialog.dispose()
        }
    } finally {
        if (previous == null) System.clearProperty(property)
        else System.setProperty(property, previous)
    }
}
