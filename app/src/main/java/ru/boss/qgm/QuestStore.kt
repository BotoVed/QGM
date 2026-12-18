package ru.boss.qgm

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

/**
 * Работа с папкой квеста, выбранной через SAF.
 * Папка содержит quest.json и аудиофайлы (в корне или в подкаталогах — индексируем всё дерево).
 */
class QuestStore(private val context: Context) {

    private var tree: DocumentFile? = null
    private var fileIndex: Map<String, Uri> = emptyMap()   // имя файла (lowercase) -> Uri

    fun open(treeUri: Uri): Boolean {
        context.contentResolver.takePersistableUriPermission(
            treeUri,
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return false
        tree = root
        val index = HashMap<String, Uri>()
        indexTree(root, index)
        fileIndex = index
        return true
    }

    private fun indexTree(dir: DocumentFile, out: MutableMap<String, Uri>) {
        for (f in dir.listFiles()) {
            if (f.isDirectory) indexTree(f, out)
            else f.name?.let { out[it.lowercase()] = f.uri }
        }
    }

    /** Прочитать и распарсить quest.json. null, если файла нет или он битый. */
    fun loadQuest(): Quest? {
        val jsonUri = fileIndex["quest.json"] ?: return null
        val text = try {
            context.contentResolver.openInputStream(jsonUri)?.bufferedReader()?.use { it.readText() }
        } catch (e: Exception) {
            return null
        } ?: return null
        return try {
            QuestParser.parse(text)
        } catch (e: Exception) {
            null
        }
    }

    fun resolve(fileName: String?): Uri? {
        if (fileName.isNullOrEmpty()) return null
        return fileIndex[fileName.lowercase()]
    }

    fun hasQuestJson(): Boolean = fileIndex.containsKey("quest.json")
}
