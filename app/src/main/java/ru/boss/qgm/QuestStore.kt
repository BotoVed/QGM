package ru.boss.qgm

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

/**
 * Работа с папкой квеста через SAF.
 * Папка содержит quest.json и аудиофайлы (в корне или в подкаталогах — индексируем всё дерево).
 */
class QuestStore(private val context: Context) {

    private var tree: DocumentFile? = null
    private var fileIndex: Map<String, Uri> = emptyMap()   // имя файла (lowercase) -> Uri

    fun open(treeUri: Uri): Boolean = when (treeUri.scheme) {
        "file" -> {
            // Отладка/тесты: локальная папка (эмулятор, Robolectric)
            val path = java.io.File(treeUri.path ?: "/")
            if (path.isDirectory) openDoc(DocumentFile.fromFile(path)) else false
        }
        else -> {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                        or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            DocumentFile.fromTreeUri(context, treeUri)?.let { openDoc(it) } ?: false
        }
    }

    /** Переключиться на подпапку (например, распакованный из zip квест). */
    fun openDoc(dir: DocumentFile): Boolean {
        tree = dir
        val index = HashMap<String, Uri>()
        indexTree(dir, index)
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
        // quest.json может ссылаться с префиксом каталога ("audio/hint1.wav"),
        // а индекс хранит голые имена — сравниваем по базовому имени.
        return fileIndex[fileName.lowercase()]
            ?: fileIndex[fileName.substringAfterLast('/').lowercase()]
    }

    fun hasQuestJson(): Boolean = fileIndex.containsKey("quest.json")

    /** Метаданные квеста из произвольной папки (для плиток пикера). */
    fun peekMetaFor(dir: DocumentFile): Triple<String, String?, String?>? {
        val f = dir.findFile("quest.json") ?: return null
        val text = try {
            context.contentResolver.openInputStream(f.uri)?.bufferedReader()?.use { it.readText() }
        } catch (e: Exception) { return null } ?: return null
        return try {
            val o = org.json.JSONObject(text)
            Triple(
                o.optString("title", "").ifBlank { dir.name ?: "квест" },
                o.optString("cover", "").takeIf { it.isNotEmpty() },
                o.optString("description", "").takeIf { it.isNotEmpty() },
            )
        } catch (e: Exception) { null }
    }

    /** Разрешить файл внутри произвольной папки квеста (для постеров в модалке). */
    fun resolveForDoc(dir: DocumentFile, fileName: String?): Uri? {
        if (fileName.isNullOrEmpty()) return null
        val needle = fileName.substringAfterLast('/').lowercase()
        return findFileDeep(dir, needle)?.uri
    }

    private fun findFileDeep(dir: DocumentFile, needle: String): DocumentFile? {
        for (f in dir.listFiles()) {
            if (f.isDirectory) {
                findFileDeep(f, needle)?.let { return it }
            } else if (f.name?.lowercase() == needle) return f
        }
        return null
    }

    companion object {
        /** Папки-квесты внутри корня: сам корень (если quest.json в нём) + подпапки, где есть quest.json. */
        fun questFoldersIn(root: DocumentFile): List<DocumentFile> {
            val out = mutableListOf<DocumentFile>()
            val seen = HashSet<String>()
            if (root.isFileListed("quest.json")) out.add(root)
            for (d in root.listFiles()) {
                if (d.isDirectory && hasQuestJsonDeep(d) && seen.add(d.uri.toString())) out.add(d)
            }
            return out
        }

        private fun hasQuestJsonDeep(dir: DocumentFile): Boolean {
            for (f in dir.listFiles()) {
                if (!f.isDirectory && f.name?.lowercase() == "quest.json") return true
                if (f.isDirectory && hasQuestJsonDeep(f)) return true
            }
            return false
        }

        private fun DocumentFile.isFileListed(name: String): Boolean =
            listFiles().any { !it.isDirectory && it.name?.lowercase() == name }
    }
}
