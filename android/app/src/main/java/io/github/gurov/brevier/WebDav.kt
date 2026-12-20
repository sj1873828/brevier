package io.github.gurov.brevier

import android.util.Base64
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Сохранение страницы на сервер читателя по WebDAV: `PUT` файла в папку,
 * которую он сам назвал в настройках, с его именем и паролем (Basic).
 * HTTP разрешён наравне с HTTPS — домашний сервер (dufs и подобные)
 * часто живёт без сертификата; адрес называет читатель, не страница.
 */
object WebDav {
    /**
     * Положить `file` как `name` в папку `folder`. Папок по пути может
     * не быть — создаём `MKCOL` по сегментам, «уже есть» не ошибка.
     * Возвращает код HTTP последнего запроса; бросает при сети.
     */
    fun put(folder: String, user: String, password: String, name: String, file: File): Int {
        val base = folder.trim().trimEnd('/')
        require(base.startsWith("http://") || base.startsWith("https://")) { "not http" }
        val auth = if (user.isEmpty()) null else
            "Basic " + Base64.encodeToString("$user:$password".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        makeFolders(base, auth)
        val target = "$base/${encode(name)}"
        val connection = open(target, auth, "PUT")
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "text/markdown; charset=utf-8")
        connection.setFixedLengthStreamingMode(file.length())
        file.inputStream().use { input -> connection.outputStream.use { input.copyTo(it) } }
        val code = connection.responseCode
        connection.disconnect()
        return code
    }

    /** `MKCOL` каждому сегменту пути после хоста; существующая папка ответит 405. */
    private fun makeFolders(base: String, auth: String?) {
        val url = URL(base)
        val segments = url.path.split('/').filter { it.isNotEmpty() }
        var at = "${url.protocol}://${url.authority}"
        for (segment in segments) {
            at += "/$segment"
            try {
                val connection = open(at, auth, "MKCOL")
                connection.responseCode
                connection.disconnect()
            } catch (failure: Exception) {
                // PUT ниже скажет честнее, что не вышло.
                return
            }
        }
    }

    private fun open(target: String, auth: String?, method: String): HttpURLConnection =
        (URL(target).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 60_000
            if (auth != null) setRequestProperty("Authorization", auth)
        }

    /** Имя файла в путь: пробелы и `#` не должны ломать адрес. */
    private fun encode(name: String): String =
        URLEncoder.encode(name, "UTF-8").replace("+", "%20")
}
