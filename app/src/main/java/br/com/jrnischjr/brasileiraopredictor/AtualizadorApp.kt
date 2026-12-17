package br.com.jrnischjr.brasileiraopredictor

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val versionCode: Long,
    val versionName: String,
    val notes: String,
    val apkUrl: String
)

object AtualizadorApp {
    // Fase 4 — atualização automática SOMENTE na fase de teste (APK
    // instalado fora da loja): checagem priorizada ao abrir o app,
    // silenciosa sem novidade ou erro, reaproveitando este atualizador.
    //
    // ⚠️ VERSÃO PLAY STORE: virar esta chave para `false` no build de
    // publicação. Na loja quem atualiza é a Play Store; instalador
    // próprio pode violar a política dela. Com `false`, a checagem
    // automática não roda e o botão "PROCURAR ATUALIZAÇÃO" some das
    // Configurações — nenhum aviso de atualização fora da loja.
    const val ATUALIZACAO_AUTOMATICA_FASE_TESTE = true

    private const val RELEASE_API =
        "https://api.github.com/repos/jrnischjr-max/brasileirao-predictor-2026/releases/latest"
    private const val APK_NAME = "Brasileirao-Predictor.apk"

    fun verificar(activity: Activity, callback: (ReleaseInfo?, String) -> Unit) {
        Thread {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(RELEASE_API).openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = 15000
                connection.readTimeout = 20000
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("User-Agent", "Brasileirao-Predictor-Android")
                val code = connection.responseCode
                if (code !in 200..299) throw IllegalStateException("GitHub respondeu HTTP $code.")
                val release = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                val tag = release.optString("tag_name")
                // Tags de release por edição, espelhando o versionCode do
                // build.gradle.kts: 2026 = 10000+N (brasileirao-build-N),
                // 2027 = 20000+N (profeta-2027-build-N). Assim o APK de
                // teste 2027 nunca recebe oferta de "atualizar" para uma
                // release 2026 (versionCode menor) — só avisa quando
                // existir release da própria edição mais nova que a
                // instalada.
                val casamento2027 = Regex("^profeta-2027-build-(\\d+)$").matchEntire(tag)
                val casamento2026 = Regex("^brasileirao-build-(\\d+)$").matchEntire(tag)
                val build = (casamento2027 ?: casamento2026)?.groupValues?.get(1)?.toLongOrNull()
                    ?: throw IllegalStateException("A versão publicada não possui um número válido.")
                val baseVersionCode = if (casamento2027 != null) 20000L else 10000L
                val asset = release.optJSONArray("assets")
                var apkUrl = ""
                if (asset != null) {
                    for (i in 0 until asset.length()) {
                        val item = asset.optJSONObject(i) ?: continue
                        if (item.optString("name") == APK_NAME) {
                            apkUrl = item.optString("browser_download_url")
                            break
                        }
                    }
                }
                if (apkUrl.isBlank()) throw IllegalStateException("O APK da publicação não foi encontrado.")
                val remoteVersionCode = baseVersionCode + build
                val packageInfo = activity.packageManager.getPackageInfo(activity.packageName, 0)
                val installedVersion = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode else packageInfo.versionCode.toLong()
                val info = ReleaseInfo(
                    versionCode = remoteVersionCode,
                    versionName = release.optString("name", "Build $build"),
                    notes = release.optString("body", ""),
                    apkUrl = apkUrl
                )
                activity.runOnUiThread {
                    if (remoteVersionCode > installedVersion) callback(info, "Nova versão disponível.")
                    else callback(null, "Seu Brasileirão, o Profeta já está atualizado.")
                }
            } catch (error: Exception) {
                activity.runOnUiThread { callback(null, "Não foi possível verificar atualizações: ${error.message ?: "erro de conexão"}") }
            } finally {
                connection?.disconnect()
            }
        }.start()
    }

    fun baixarEInstalar(activity: Activity, info: ReleaseInfo, callback: (String) -> Unit) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            activity.runOnUiThread {
                callback("Autorize a instalação de aplicativos para o Brasileirão, o Profeta e toque novamente em verificar atualização.")
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                )
            }
            return
        }
        Thread {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(info.apkUrl).openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = 20000
                connection.readTimeout = 90000
                connection.setRequestProperty("User-Agent", "Brasileirao-Predictor-Android")
                val code = connection.responseCode
                if (code !in 200..299) throw IllegalStateException("Falha no download: HTTP $code.")
                val folder = File(activity.cacheDir, "updates").apply { mkdirs() }
                val apk = File(folder, APK_NAME)
                connection.inputStream.use { input ->
                    FileOutputStream(apk).use { output -> input.copyTo(output) }
                }
                if (!apk.exists() || apk.length() < 1_000_000L) throw IllegalStateException("O APK baixado está incompleto.")
                val uri = FileProvider.getUriForFile(
                    activity,
                    activity.packageName + ".fileprovider",
                    apk
                )
                val install = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.runOnUiThread {
                    activity.startActivity(install)
                    callback("APK baixado. Confirme a instalação na tela do Android.")
                }
            } catch (error: Exception) {
                activity.runOnUiThread { callback("Não foi possível baixar a atualização: ${error.message ?: "erro inesperado"}") }
            } finally {
                connection?.disconnect()
            }
        }.start()
    }
}
