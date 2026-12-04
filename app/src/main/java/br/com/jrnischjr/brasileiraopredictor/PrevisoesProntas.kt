package br.com.jrnischjr.brasileiraopredictor

import com.google.android.gms.tasks.Task
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.text.Normalizer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/**
 * Caminho rápido: previsões prontas do Firestore (snapshots incrementais).
 *
 * Em vez de reconstruir o Elo do zero a cada jogo (o app atual varre o
 * histórico inteiro por palpite — ~4,9 milhões de varreduras em 5
 * temporadas), o app lê a previsão já consolidada pelo servidor em
 * `seasons/{season}/predictions/{editionId}_{matchId}`:
 *
 *   1. Resolve o `matchId` da base importada: os jogos exibidos vêm do
 *      Worker (football-data.org) e o `id` deles NÃO é o `matchId` da base
 *      (API-Football ou slug openfootball). A resolução é feita por rodada:
 *      lê os 10 documentos de `seasons/{season}/matches` da rodada e casa
 *      cada jogo exibido com o jogo da base pelo par (mandante, visitante)
 *      com os nomes normalizados (ver [normalizarNomeClube]).
 *   2. Lê o ponteiro `official` e, a partir dele, a versão vigente em
 *      `versions/{versionId}` — se o status for `LOCKED_AT_KICKOFF`, usa a
 *      `frozenVersion` (a previsão congelada nunca é reescrita).
 *   3. Converte a versão em [AnalisePalpite] (probs 1X2 do Elo, placar
 *      alinhado, xG). A "forma" (V/E/D dos últimos 5 jogos) não existe no
 *      documento da previsão: ela é montada localmente a partir da lista de
 *      jogos já carregada, com o mesmo critério do motor — é só uma leitura
 *      de strings em memória, sem nenhum recálculo Elo/Poisson.
 *
 * ATENÇÃO — dois pré-requisitos fora deste arquivo:
 *
 *   a) O pipeline de snapshots (PR #4/#5) documenta o ponteiro em
 *      `.../predictions/{doc}/official`, mas esse caminho tem 5 segmentos
 *      e NÃO é um documento válido no Firestore: o `_ref` do pipeline
 *      quebra com IndexError na primeira escrita live (só não apareceu
 *      porque a validação offline usa arquivos). O caminho válido é
 *      `.../predictions/{doc}/official/current` (6 segmentos), e é ele
 *      que este arquivo lê. O pipeline precisa da correção correspondente
 *      (trocar `f"{base}/official"` por `f"{base}/official/current"`)
 *      antes de qualquer consolidação live.
 *   b) As regras do Firestore ainda não cobrem `seasons/` (leitura
 *      negada para o SDK do app). Enquanto não forem publicadas, toda
 *      leitura aqui falha com permissão negada — e o fallback local assume.
 *
 * Fallback obrigatório: qualquer falha (sem previsão pronta, sem rede,
 * sem permissão, tempo esgotado, jogo sem `temporada` explícita) devolve
 * um mapa vazio ou parcial, e a tela calcula localmente com [MotorPalpites]
 * os jogos que faltarem. O app nunca fica sem palpite por causa do caminho
 * rápido, e o motor não foi alterado.
 */
object PrevisoesProntas {

    private const val COMPETITION_ID = "brasileirao-serie-a"

    // O caminho rápido nunca pode travar a tela: sem resposta neste prazo,
    // desiste e deixa o cálculo local assumir.
    private const val TIMEOUT_MS = 15_000L

    fun editionIdFor(season: Int): String = "$COMPETITION_ID-$season"

    /**
     * Mesma identidade que a tela usa como chave de `analisesPorJogo`:
     * o `id` do Worker, ou rodada+data+times quando ele vem vazio.
     */
    fun idDoJogo(jogo: JSONObject): String {
        val mandante = nomeExibicaoClube(
            jogo.optJSONObject("mandante")?.optString("nome", "") ?: ""
        )
        val visitante = nomeExibicaoClube(
            jogo.optJSONObject("visitante")?.optString("nome", "") ?: ""
        )
        return jogo.optString("id").ifBlank {
            "${jogo.optString("rodada")}_${jogo.optString("data")}_${mandante}_${visitante}"
        }
    }

    /** Temporada explícita da partida. 0 = sem temporada: sem caminho rápido. */
    fun temporadaDoJogo(jogo: JSONObject): Int = jogo.optInt("temporada", 0)

    // ------------------------------------------------------------------
    // Normalização de nomes de clubes (resolução base x Worker)
    // ------------------------------------------------------------------

    private val PALAVRAS_DESCARTADAS = setOf(
        "clube", "club", "sport", "sc", "ec", "se", "fc", "cr", "fr", "fbpa",
        "aa", "ac", "ca", "es", "de", "do", "da", "dos", "das",
        "foot", "ball", "associacao", "futebol", "paulista"
    )

    // Casos que a normalização por si só não casa:
    // "América FC" (Worker) x "América Mineiro" (base).
    private val APELIDOS = mapOf(
        "america" to "america mineiro"
    )

    /**
     * Normaliza um nome de clube para comparação entre fontes:
     * minúsculas, sem acento, "athletico" -> "atletico", sem os
     * qualificadores (Clube, SC, EC, FC, ...) e sem "paulista".
     * Ex.: "Sport Club do Recife" e "Sport Recife" viram "recife";
     * "SC Corinthians Paulista" e "Corinthians" viram "corinthians".
     */
    fun normalizarNomeClube(nome: String): String {
        val semAcento = Normalizer.normalize(nome, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        val tokens = semAcento.lowercase()
            .replace("athletico", "atletico")
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotBlank() && it !in PALAVRAS_DESCARTADAS }
        val base = tokens.joinToString(" ")
        return APELIDOS[base] ?: base
    }

    // ------------------------------------------------------------------
    // Entrada: previsões prontas da rodada
    // ------------------------------------------------------------------

    /**
     * Busca as previsões prontas dos jogos da rodada. Devolve só os jogos
     * resolvidos (chave = [idDoJogo]); os demais ficam para o cálculo local.
     * Nunca lança exceção: qualquer falha devolve mapa vazio ou parcial.
     */
    suspend fun buscarParaRodada(
        jogosDaRodada: List<JSONObject>,
        todosJogos: List<JSONObject>
    ): Map<String, AnalisePalpite> {
        if (jogosDaRodada.isEmpty()) return emptyMap()
        return try {
            withTimeoutOrNull(TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    val resultado = mutableMapOf<String, AnalisePalpite>()
                    jogosDaRodada
                        .filter { temporadaDoJogo(it) > 0 }
                        .groupBy { temporadaDoJogo(it) }
                        .forEach { (temporada, jogos) ->
                            resultado += buscarParaTemporada(temporada, jogos, todosJogos)
                        }
                    resultado
                }
            } ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private suspend fun buscarParaTemporada(
        season: Int,
        jogos: List<JSONObject>,
        todosJogos: List<JSONObject>
    ): Map<String, AnalisePalpite> {
        val rodada = jogos.firstOrNull()?.optInt("rodada") ?: return emptyMap()
        val db = FirebaseFirestore.getInstance()

        // 1. Resolve matchId: os 10 jogos da base nesta rodada.
        val partidas = try {
            db.collection("seasons").document(season.toString())
                .collection("matches")
                .whereEqualTo("round", rodada)
                .get().aguardar()
        } catch (_: Exception) {
            return emptyMap()
        }
        val indice = mutableMapOf<String, String>()
        for (doc in partidas.documents) {
            val matchId = doc.getString("matchId") ?: continue
            val casa = normalizarNomeClube(doc.getString("mandante.nome").orEmpty())
            val fora = normalizarNomeClube(doc.getString("visitante.nome").orEmpty())
            if (casa.isNotBlank() && fora.isNotBlank()) {
                indice.putIfAbsent("$casa|$fora", matchId)
            }
        }
        if (indice.isEmpty()) return emptyMap()

        // 2. Lê o ponteiro e a versão vigente de cada jogo resolvido.
        val editionId = editionIdFor(season)
        val resultado = mutableMapOf<String, AnalisePalpite>()
        for (jogo in jogos) {
            val analise = buscarPrevisaoDoJogo(db, season, editionId, jogo, indice, todosJogos)
                ?: continue
            resultado[idDoJogo(jogo)] = analise
        }
        return resultado
    }

    private suspend fun buscarPrevisaoDoJogo(
        db: FirebaseFirestore,
        season: Int,
        editionId: String,
        jogo: JSONObject,
        indice: Map<String, String>,
        todosJogos: List<JSONObject>
    ): AnalisePalpite? {
        val casa = normalizarNomeClube(
            jogo.optJSONObject("mandante")?.optString("nome").orEmpty()
        )
        val fora = normalizarNomeClube(
            jogo.optJSONObject("visitante")?.optString("nome").orEmpty()
        )
        val matchId = indice["$casa|$fora"] ?: return null
        val docId = "${editionId}_$matchId"
        val previsoes = db.collection("seasons").document(season.toString())
            .collection("predictions").document(docId)

        val official = try {
            // Ver o comentário no topo: o caminho válido do ponteiro é
            // `official/current` (o pipeline documenta `official`, que
            // não é um documento válido no Firestore).
            previsoes.collection("official").document("current")
                .get().aguardar()
        } catch (_: Exception) {
            return null
        }
        if (!official.exists()) return null
        val status = official.getString("status")
        val versionId = if (status == "LOCKED_AT_KICKOFF") {
            official.getString("frozenVersion")
                ?: official.getString("currentVersion")
        } else {
            official.getString("currentVersion")
        } ?: return null

        val versao = try {
            previsoes.collection("versions").document(versionId)
                .get().aguardar()
        } catch (_: Exception) {
            return null
        }
        if (!versao.exists()) return null
        return analiseAPartirDaVersao(jogo, versao, todosJogos)
    }

    private fun analiseAPartirDaVersao(
        jogo: JSONObject,
        versao: com.google.firebase.firestore.DocumentSnapshot,
        todosJogos: List<JSONObject>
    ): AnalisePalpite? {
        val probs = versao.get("probs") as? Map<*, *> ?: return null
        val score = versao.get("score") as? Map<*, *> ?: return null
        val xg = versao.get("expectedGoals") as? Map<*, *> ?: return null
        val pCasa = (probs["home"] as? Number)?.toDouble() ?: return null
        val pEmpate = (probs["draw"] as? Number)?.toDouble() ?: return null
        val pFora = (probs["away"] as? Number)?.toDouble() ?: return null
        val placarCasa = (score["home"] as? Number)?.toInt() ?: return null
        val placarFora = (score["away"] as? Number)?.toInt() ?: return null
        val xgCasa = (xg["home"] as? Number)?.toDouble() ?: return null
        val xgFora = (xg["away"] as? Number)?.toDouble() ?: return null

        val dataAlvo = jogo.optString("data").take(10)
        val nomeCasa = jogo.optJSONObject("mandante")?.optString("nome").orEmpty()
        val nomeFora = jogo.optJSONObject("visitante")?.optString("nome").orEmpty()

        // Mesmo arredondamento do motor: inteiros somam 100.
        val pCasaInt = pCasa.roundToInt()
        val pEmpateInt = pEmpate.roundToInt()
        val pForaInt = 100 - pCasaInt - pEmpateInt

        return AnalisePalpite(
            probCasa = pCasaInt,
            probEmpate = pEmpateInt,
            probFora = pForaInt,
            placarCasa = placarCasa,
            placarFora = placarFora,
            formaCasa = formaRecenteLocal(nomeCasa, todosJogos, dataAlvo),
            formaFora = formaRecenteLocal(nomeFora, todosJogos, dataAlvo),
            probCasaExata = pCasa,
            probEmpateExata = pEmpate,
            probForaExata = pFora,
            golsEsperadosCasa = xgCasa,
            golsEsperadosFora = xgFora
        )
    }

    /**
     * "Forma" (V/E/D dos últimos 5 jogos) montada localmente, com o mesmo
     * critério do motor ([MotorPalpites.formaRecente] sem o fator numérico):
     * só jogos finalizados antes da data-alvo, os 5 mais recentes, do mais
     * recente ao mais antigo. É uma leitura de strings na lista já carregada
     * — não há recálculo Elo/Poisson aqui.
     */
    private fun formaRecenteLocal(
        nome: String,
        todosJogos: List<JSONObject>,
        dataAlvo: String
    ): String {
        if (nome.isBlank() || dataAlvo.isBlank()) return "Sem histórico"
        val recentes = todosJogos.filter { partida ->
            val situacao = partida.optString("situacao").uppercase()
            if (situacao !in listOf("FINISHED", "FINALIZADO", "AWARDED")) return@filter false
            val data = partida.optString("data").take(10)
            if (data.isBlank() || data >= dataAlvo) return@filter false
            val casa = partida.optJSONObject("mandante")?.optString("nome").orEmpty()
            val fora = partida.optJSONObject("visitante")?.optString("nome").orEmpty()
            casa.equals(nome, true) || fora.equals(nome, true)
        }.sortedBy { it.optString("data") }.takeLast(5).reversed()
        if (recentes.isEmpty()) return "Sem histórico"
        val forma = recentes.joinToString("") { partida ->
            val placar = partida.optJSONObject("placar") ?: return@joinToString ""
            val gc = placar.optInt("mandante", -1)
            val gf = placar.optInt("visitante", -1)
            if (gc < 0 || gf < 0) return@joinToString ""
            val emCasa = partida.optJSONObject("mandante")
                ?.optString("nome").orEmpty().equals(nome, true)
            val feitos = if (emCasa) gc else gf
            val sofridos = if (emCasa) gf else gc
            when {
                feitos > sofridos -> "V"
                feitos == sofridos -> "E"
                else -> "D"
            }
        }
        return forma.ifBlank { "Sem histórico" }
    }

    private suspend fun <T> Task<T>.aguardar(): T =
        suspendCancellableCoroutine { cont ->
            addOnSuccessListener { resultado -> cont.resume(resultado) }
            addOnFailureListener { erro -> cont.resumeWithException(erro) }
            addOnCanceledListener { cont.cancel() }
        }
}
