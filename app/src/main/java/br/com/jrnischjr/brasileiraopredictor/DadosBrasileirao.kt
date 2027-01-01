package br.com.jrnischjr.brasileiraopredictor

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.firebase.firestore.FirebaseFirestore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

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
        // Classificação zerada de pré-temporada nunca é servida do
        // cache: ela não pode mascarar a tabela real quando a bola
        // rolar. Cache antigo desse tipo é ignorado (não apagado).
        val cache = appContext?.let { lerCache(it, endpoint, season) }
            ?.takeUnless {
                endpoint == "fd-standings" &&
                    it.optString("fonte") == "firestore-cbf"
            }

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

                // 404 = a football-data ainda não publicou a temporada
                // (ex.: 2027 com a tabela da CBF já divulgada). Antes de
                // declarar "sem jogos", tenta a tabela importada no
                // Firestore (seasons/{season}/matches). Não substitui um
                // cache já exibido por "sem jogos".
                if (codigo == 404) {
                    if (cache == null &&
                        !entregarFallbackFirestore(
                            endpoint, season, appContext, callback
                        )
                    ) {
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
                    // 5xx do fornecedor (ex.: HTTP 500 da football-data
                    // para a classificação 2027 em 01/01/2027): sem
                    // cache, tenta o fallback da tabela importada —
                    // mas só entrega se a pré-temporada estiver
                    // comprovada. Sem prova, o erro continua erro.
                    if (cache == null &&
                        TabelaFirestore.deveUsarFallback(codigo, null) &&
                        entregarFallbackFirestore(
                            endpoint, season, appContext, callback,
                            exigirPreTemporada = true
                        )
                    ) {
                        return@Thread
                    }
                    throw Exception("Erro do servidor: HTTP $codigo")
                }

                val dados = JSONObject(resposta)

                // 200 sem jogos/clubes também é temporada não publicada
                // na football-data: mesmo fallback do 404, sem gravar
                // cache vazio por cima de nada.
                val chaveLista = when (endpoint) {
                    "fd-matches" -> "jogos"
                    "fd-standings" -> "classificacao"
                    else -> null
                }
                if (chaveLista != null &&
                    TabelaFirestore.deveUsarFallback(
                        codigo, dados.optJSONArray(chaveLista)?.length()
                    ) &&
                    entregarFallbackFirestore(
                        endpoint, season, appContext, callback
                    )
                ) {
                    return@Thread
                }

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

    /**
     * Fallback da pré-temporada: lê os jogos importados em
     * seasons/{season}/matches (tabela oficial da CBF) e entrega o
     * mesmo payload que o Worker entregaria — jogos para fd-matches,
     * classificação zerada para fd-standings. Roda na thread de rede
     * de [buscarDados] e posta o callback na thread principal.
     * Devolve false (sem chamar o callback) quando não há tabela
     * importada ou a leitura falha: aí o chamador mantém o estado
     * legítimo "temporada sem jogos". Somente leitura.
     */
    private fun entregarFallbackFirestore(
        endpoint: String,
        season: Int,
        context: Context?,
        callback: (JSONObject?, String?, Boolean) -> Unit,
        exigirPreTemporada: Boolean = false
    ): Boolean {
        if (endpoint != "fd-matches" && endpoint != "fd-standings") {
            return false
        }
        val documentos = try {
            val snapshot = Tasks.await(
                FirebaseFirestore.getInstance()
                    .collection("seasons").document(season.toString())
                    .collection("matches")
                    .get(),
                20, TimeUnit.SECONDS
            )
            snapshot.documents.mapNotNull { doc ->
                doc.data?.let { mapaParaJson(it) }
            }
        } catch (_: Exception) {
            return false
        }
        if (documentos.isEmpty()) return false
        if (exigirPreTemporada) {
            val hoje = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .format(Date())
            if (!TabelaFirestore.emPreTemporada(documentos, hoje)) {
                return false
            }
        }
        val dados = if (endpoint == "fd-matches") {
            TabelaFirestore.montarJogos(documentos, season)
        } else {
            TabelaFirestore.montarClassificacaoZerada(documentos, season)
        }
        val total = if (endpoint == "fd-matches") {
            dados.optInt("totalJogos")
        } else {
            dados.optInt("totalClubes")
        }
        if (total == 0) return false
        // A classificação zerada não vai para o cache: quando a
        // tabela real existir, ela entra direto da rede.
        if (endpoint != "fd-standings") {
            gravarCache(context, endpoint, season, dados)
        }
        Handler(Looper.getMainLooper()).post {
            callback(dados, null, false)
        }
        return true
    }

    private fun mapaParaJson(mapa: Map<String, Any?>): JSONObject {
        val json = JSONObject()
        for ((chave, valor) in mapa) {
            json.put(chave, valorParaJson(valor))
        }
        return json
    }

    private fun valorParaJson(valor: Any?): Any = when (valor) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().apply {
            for ((chave, item) in valor) {
                put(chave.toString(), valorParaJson(item))
            }
        }
        is List<*> -> JSONArray().apply {
            valor.forEach { put(valorParaJson(it)) }
        }
        else -> valor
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
