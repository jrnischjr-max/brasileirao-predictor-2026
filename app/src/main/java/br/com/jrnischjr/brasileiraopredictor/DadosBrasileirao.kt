package br.com.jrnischjr.brasileiraopredictor

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object DadosBrasileirao {

    private const val BASE_URL =
        "https://cold-sbrasileirao-predictor-apiilence-07ef.jrnischjr.workers.dev/"

    // Cache local particionado por competição e temporada (contrato §3.3):
    // `cache_jogos_{competitionId}_{season}.json` e equivalentes. O cache
    // de uma temporada nunca é lido como se fosse de outra. Os arquivos
    // antigos (`cache_jogos_2026.json` etc.) não são apagados nem
    // renomeados: continuam no disco servindo a edição-laboratório 2026.
    private fun nomeCache(endpoint: String, season: Int): String? {
        val competicao = EditionConfig.COMPETITION_ID
        return when (endpoint) {
            "fd-matches" -> "cache_jogos_${competicao}_$season.json"
            "fd-standings" -> "cache_classificacao_${competicao}_$season.json"
            "fd-history" -> "cache_historico_${competicao}_$season.json"
            else -> null
        }
    }

    private fun arquivoCache(context: Context, endpoint: String, season: Int): File? {
        val nome = nomeCache(endpoint, season) ?: return null
        return File(context.applicationContext.cacheDir, nome)
    }

    private fun lerCache(context: Context?, endpoint: String, season: Int): JSONObject? {
        if (context == null) return null
        return try {
            val arquivo = arquivoCache(context, endpoint, season) ?: return null
            if (!arquivo.exists() || arquivo.length() == 0L) return null
            JSONObject(arquivo.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun gravarCache(context: Context?, endpoint: String, season: Int, dados: JSONObject) {
        if (context == null) return
        try {
            val arquivo = arquivoCache(context, endpoint, season) ?: return
            val temporario = File(arquivo.parentFile, "${arquivo.name}.tmp")
            temporario.writeText(dados.toString(), Charsets.UTF_8)
            if (!temporario.renameTo(arquivo)) {
                arquivo.writeText(dados.toString(), Charsets.UTF_8)
                temporario.delete()
            }
        } catch (_: Exception) {
            // Falha de cache nunca pode impedir o uso dos dados da rede.
        }
    }

    /**
     * Busca um endpoint do Worker para uma temporada explícita. Toda
     * chamada 2027 envia `&season={season}` — o Worker aceita o
     * parâmetro, mas seu padrão sem ele continua fixo em 2026 (ver
     * docs/CONTRATO_TEMPORADA_2027.md §2.2); o app nunca depende
     * desse padrão.
     *
     * O terceiro parâmetro do callback (`temporadaSemJogos`) é true
     * quando o upstream responde 404: a temporada existe no contrato,
     * mas ainda não tem jogos publicados. É um estado vazio legítimo,
     * não um erro — a tela exibe "temporada ainda sem jogos" e nunca
     * cai para outra temporada nem mostra dados de 2026 no lugar.
     */
    private fun buscarDados(
        endpoint: String,
        season: Int,
        callback: (JSONObject?, String?, Boolean) -> Unit,
        context: Context? = null,
        timeoutMs: Int = 15000
    ) {
        val appContext = context?.applicationContext
        val cache = appContext?.let { lerCache(it, endpoint, season) }

        // Mostra o conteúdo salvo antes de iniciar a atualização remota.
        if (cache != null) {
            Handler(Looper.getMainLooper()).post {
                callback(cache, null, false)
            }
        }

        Thread {
            var conexao: HttpURLConnection? = null
            try {
                val url = URL("${BASE_URL}?endpoint=$endpoint&season=$season")
                conexao = url.openConnection() as HttpURLConnection
                conexao.requestMethod = "GET"
                conexao.connectTimeout = timeoutMs
                conexao.readTimeout = timeoutMs

                val codigo = conexao.responseCode

                // 404 = temporada sem jogos publicados (ex.: 2027 antes
                // da CBF divulgar a tabela). Não grava cache e não
                // substitui um cache já exibido por "sem jogos".
                if (codigo == 404) {
                    if (cache == null) {
                        Handler(Looper.getMainLooper()).post {
                            callback(null, null, true)
                        }
                    }
                    return@Thread
                }

                val fluxo = if (codigo in 200..299) conexao.inputStream else conexao.errorStream
                val resposta = fluxo?.bufferedReader()?.use { it.readText() }
                    ?: throw Exception("Resposta vazia do servidor.")

                if (codigo !in 200..299) {
                    throw Exception("Erro do servidor: HTTP $codigo")
                }

                val dados = JSONObject(resposta)
                gravarCache(appContext, endpoint, season, dados)

                Handler(Looper.getMainLooper()).post {
                    callback(dados, null, false)
                }
            } catch (erro: Exception) {
                // Se já exibimos o cache, não substituímos a tela por um erro de rede.
                if (cache == null) {
                    Handler(Looper.getMainLooper()).post {
                        callback(null, erro.message ?: "Falha ao buscar os dados.", false)
                    }
                }
            } finally {
                conexao?.disconnect()
            }
        }.start()
    }

    fun buscarJogos(
        callback: (JSONObject?, String?, Boolean) -> Unit
    ) = buscarJogos(null, EditionConfig.SEASON, callback)

    fun buscarJogos(
        context: Context?,
        season: Int = EditionConfig.SEASON,
        callback: (JSONObject?, String?, Boolean) -> Unit
    ) {
        buscarDados("fd-matches", season, callback, context)
    }

    fun buscarClassificacao(
        callback: (JSONObject?, String?, Boolean) -> Unit
    ) = buscarClassificacao(null, EditionConfig.SEASON, callback)

    fun buscarClassificacao(
        context: Context?,
        season: Int = EditionConfig.SEASON,
        callback: (JSONObject?, String?, Boolean) -> Unit
    ) {
        buscarDados("fd-standings", season, callback, context)
    }

    fun buscarHistorico(
        callback: (JSONObject?, String?, Boolean) -> Unit
    ) = buscarHistorico(null, EditionConfig.SEASON, callback)

    fun buscarHistorico(
        context: Context?,
        season: Int = EditionConfig.SEASON,
        callback: (JSONObject?, String?, Boolean) -> Unit
    ) {
        buscarDados("fd-history", season, callback, context, timeoutMs = 90000)
    }
}
