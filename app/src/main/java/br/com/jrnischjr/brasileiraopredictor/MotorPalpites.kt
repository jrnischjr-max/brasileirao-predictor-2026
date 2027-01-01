
package br.com.jrnischjr.brasileiraopredictor

import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class Probabilidades1X2(
    val casa: Double,
    val empate: Double,
    val fora: Double,
    // Forca Elo de cada time antes do desconto de desfalque (null =
    // fonte sem rating, ex.: previsao pronta sem snapshot lido).
    val eloCasa: Double? = null,
    val eloFora: Double? = null
)

// Conversao das probabilidades da previsao pronta (pipeline Python):
// o documento grava probs como fracao 0-1, mas o contrato interno do
// app (MotorPalpites/AnalisePalpite) e percentual 0-100. Sem o x100,
// 0,4127 arredondava para 0 e o resto (100) caia no visitante
// (bug visto na Build 35: Athletico x Santos 0/0/100 com placar 2x1).
data class ProbabilidadesProntas(
    val exatas: Probabilidades1X2,
    val casaInt: Int,
    val empateInt: Int,
    val foraInt: Int
)

object PrevisaoPronta {

    fun converterProbs(home: Double, draw: Double, away: Double):
        ProbabilidadesProntas {
        val exatas = Probabilidades1X2(
            casa = home * 100.0,
            empate = draw * 100.0,
            fora = away * 100.0
        )
        // Mesmo arredondamento do motor: inteiros somam 100.
        val casaInt = exatas.casa.roundToInt()
        val empateInt = exatas.empate.roundToInt()
        return ProbabilidadesProntas(
            exatas = exatas,
            casaInt = casaInt,
            empateInt = empateInt,
            foraInt = 100 - casaInt - empateInt
        )
    }
}

data class AnalisePalpite(
    val probCasa: Int,
    val probEmpate: Int,
    val probFora: Int,
    val placarCasa: Int,
    val placarFora: Int,
    val formaCasa: String,
    val formaFora: String,
    val probCasaExata: Double,
    val probEmpateExata: Double,
    val probForaExata: Double,
    val golsEsperadosCasa: Double,
    val golsEsperadosFora: Double,
    // Ajustes de desfalque deste palpite (vazio = nenhum).
    val ajustesDesfalques: List<String> = emptyList(),
    // Forca Elo (historico) de cada time; null = sem rating na fonte.
    val eloCasa: Double? = null,
    val eloFora: Double? = null,
    // false na previsao pronta: o pipeline ainda nao desconta o
    // desfalque nas probs gravadas (so o motor local desconta).
    val desfalquesJaDescontados: Boolean = true
)

// Resumo "Por que esse palpite?" (pedido dele em 19/12/2026): linhas
// geradas so dos dados da analise, sem texto fixo enganoso. O que a
// fonte nao tem (Elo/forma) simplesmente nao entra.
object ResumoPalpite {

    private fun numero(valor: Double): String =
        String.format(java.util.Locale("pt", "BR"), "%.2f", valor)

    fun gerar(
        nomeCasa: String,
        nomeFora: String,
        analise: AnalisePalpite
    ): List<String> {
        val linhas = mutableListOf<String>()
        val eloCasa = analise.eloCasa
        val eloFora = analise.eloFora
        if (eloCasa != null && eloFora != null) {
            val diferenca = (eloCasa - eloFora).roundToInt()
            val leitura = when {
                diferenca >= 25 -> "$nomeCasa chega mais forte no histórico"
                diferenca <= -25 -> "$nomeFora chega mais forte no histórico"
                else -> "forças bem parelhas no histórico"
            }
            linhas += "Força (Elo do histórico): $nomeCasa " +
                "${eloCasa.roundToInt()} x ${eloFora.roundToInt()} " +
                "$nomeFora - $leitura."
        } else if (eloCasa == null && eloFora != null) {
            linhas += "$nomeCasa não tem histórico na base do Profeta " +
                "(entra na força padrão); $nomeFora tem Elo " +
                "${eloFora.roundToInt()}."
        } else if (eloCasa != null && eloFora == null) {
            linhas += "$nomeFora não tem histórico na base do Profeta " +
                "(entra na força padrão); $nomeCasa tem Elo " +
                "${eloCasa.roundToInt()}."
        }
        linhas += "Mando de campo: jogando em casa, $nomeCasa recebe " +
            "a vantagem de mando do modelo."
        val formaCasa = analise.formaCasa
        val formaFora = analise.formaFora
        if (formaCasa != "Sem histórico" && formaFora != "Sem histórico") {
            linhas += "Forma recente (últimos 5, do mais recente): " +
                "$nomeCasa $formaCasa, $nomeFora $formaFora."
        }
        linhas += "Gols esperados: ${numero(analise.golsEsperadosCasa)} " +
            "x ${numero(analise.golsEsperadosFora)} - por isso o placar " +
            "mais provável é ${analise.placarCasa} x ${analise.placarFora}."
        if (analise.ajustesDesfalques.isNotEmpty() &&
            !analise.desfalquesJaDescontados
        ) {
            linhas += "Atenção: o desfalque acima ainda não foi " +
                "descontado nas probabilidades deste palpite pronto."
        }
        return linhas
    }

    // Forma V/E/D a partir dos ultimos jogos do snapshot
    // (cronologico: [golsFeitos, golsSofridos] por jogo). Exibe do
    // mais recente ao mais antigo, como o motor.
    fun formaDeUltimosJogos(
        jogos: List<Pair<Int, Int>>
    ): String {
        if (jogos.isEmpty()) return "Sem histórico"
        return jogos.takeLast(5).reversed().joinToString("") { (feitos, sofridos) ->
            when {
                feitos > sofridos -> "V"
                feitos == sofridos -> "E"
                else -> "D"
            }
        }
    }
}

// Camada de desfalques confirmados (17/12/2026): desconto de forca em
// pontos de Elo aplicado somente dentro da janela da ausencia.
// Caso inicial: Jorginho (Flamengo), suspensao de 4 meses da Conmebol
// decidida em 16/12/2026, retorno previsto em 15/04/2027; cabe recurso
// da defesa e da WADA, entao a janela e atualizavel editando este caso.
data class DesfalqueConfirmado(
    val jogador: String,
    val clube: String,
    val motivo: String,
    val inicio: String,
    val retornoPrevisto: String,
    val descontoElo: Double,
    val fonte: String
) {
    fun ativoEm(dataJogo: String): Boolean {
        val data = dataJogo.take(10)
        return data.isNotBlank() && data >= inicio && data < retornoPrevisto
    }

    fun descricao(): String =
        "Desfalque: $jogador ($clube) fora - $motivo, retorno previsto " +
            retornoPrevisto.split("-").reversed().joinToString("/") +
            " (-${descontoElo.toInt()} Elo)"
}

object Desfalques {
    val casos: List<DesfalqueConfirmado> = listOf(
        DesfalqueConfirmado(
            jogador = "Jorginho",
            clube = "Flamengo",
            motivo = "suspensao Conmebol",
            inicio = "2026-12-16",
            retornoPrevisto = "2027-04-15",
            descontoElo = 35.0,
            fonte = "Conmebol 16/12/2026 via UOL; recurso possivel"
        )
    )

    fun ativos(clube: String, dataJogo: String): List<DesfalqueConfirmado> =
        casos.filter { it.clube.equals(clube, true) && it.ativoEm(dataJogo) }

    fun descontoElo(clube: String, dataJogo: String): Double =
        ativos(clube, dataJogo).sumOf { it.descontoElo }
}

object MotorPalpites {

    private data class Partida(
        val casa: String,
        val fora: String,
        val golsCasa: Int,
        val golsFora: Int,
        val data: String
    )

    private fun partidasFinalizadas(
        jogos: List<JSONObject>
    ): List<Partida> {
        return jogos.mapNotNull { jogo ->
            val situacao = jogo.optString("situacao").uppercase()

            if (situacao !in listOf(
                    "FINISHED",
                    "FINALIZADO",
                    "AWARDED"
                )
            ) return@mapNotNull null

            val mandante = jogo.optJSONObject("mandante")
                ?.optString("nome", "") ?: ""

            val visitante = jogo.optJSONObject("visitante")
                ?.optString("nome", "") ?: ""

            val placar = jogo.optJSONObject("placar")
                ?: return@mapNotNull null

            val golsCasa = placar.optInt("mandante", -1)
            val golsFora = placar.optInt("visitante", -1)

            if (mandante.isBlank() || visitante.isBlank() ||
                golsCasa < 0 || golsFora < 0
            ) return@mapNotNull null

            Partida(
                mandante,
                visitante,
                golsCasa,
                golsFora,
                jogo.optString("data")
            )
        }.sortedBy { it.data }
    }

    private fun poisson(
        media: Double,
        gols: Int
    ): Double {
        var resultado = exp(-media)

        for (i in 1..gols) {
            resultado *= media / i
        }

        return resultado
    }

    // Experimento de calibracao do mando: altera somente a media de gols da casa.
    // Mantem o modelo Poisson independente e nao modifica os palpites oficiais.
    fun probabilidadesComFatorMandante(
        mediaCasa: Double,
        mediaFora: Double,
        fatorMandante: Double
    ): Probabilidades1X2 {
        val casaAjustada = (mediaCasa * fatorMandante).coerceIn(0.05, 5.0)
        var casa = 0.0
        var empate = 0.0
        var fora = 0.0

        for (gCasa in 0..10) {
            for (gFora in 0..10) {
                val chance = poisson(casaAjustada, gCasa) *
                    poisson(mediaFora, gFora)
                when {
                    gCasa > gFora -> casa += chance
                    gCasa == gFora -> empate += chance
                    else -> fora += chance
                }
            }
        }

        val total = casa + empate + fora
        if (total <= 0.0) return Probabilidades1X2(0.0, 0.0, 0.0)
        return Probabilidades1X2(
            casa = casa / total * 100.0,
            empate = empate / total * 100.0,
            fora = fora / total * 100.0
        )
    }

    // Dixon-Coles: ajusta apenas os quatro placares baixos,
    // preservando as médias de gols e normalizando as probabilidades.
    fun probabilidadesDixonColes(
        mediaCasa: Double,
        mediaFora: Double,
        rho: Double
    ): Probabilidades1X2 {
        var casa = 0.0
        var empate = 0.0
        var fora = 0.0

        for (gCasa in 0..10) {
            for (gFora in 0..10) {
                var fator = 1.0
                if (gCasa == 0 && gFora == 0) {
                    fator = 1.0 - mediaCasa * mediaFora * rho
                } else if (gCasa == 0 && gFora == 1) {
                    fator = 1.0 + mediaCasa * rho
                } else if (gCasa == 1 && gFora == 0) {
                    fator = 1.0 + mediaFora * rho
                } else if (gCasa == 1 && gFora == 1) {
                    fator = 1.0 - rho
                }

                val chance = poisson(mediaCasa, gCasa) *
                    poisson(mediaFora, gFora) * fator.coerceAtLeast(0.0)

                when {
                    gCasa > gFora -> casa += chance
                    gCasa == gFora -> empate += chance
                    else -> fora += chance
                }
            }
        }

        val total = casa + empate + fora
        if (total <= 0.0) return Probabilidades1X2(0.0, 0.0, 0.0)
        return Probabilidades1X2(
            casa = casa / total * 100.0,
            empate = empate / total * 100.0,
            fora = fora / total * 100.0
        )
    }

    private fun partidasDoTime(
        nome: String,
        partidas: List<Partida>
    ): List<Partida> {
        return partidas.filter {
            it.casa.equals(nome, true) ||
            it.fora.equals(nome, true)
        }
    }

    // Classificação reconstruída somente com jogos anteriores à partida-alvo.
    // Não usa a tabela atual, que poderia conter resultados posteriores.
    private fun estatisticasHistoricas(
        partidas: List<Partida>
    ): List<JSONObject> {
        val estatisticas = linkedMapOf<String, IntArray>()

        partidas.forEach { partida ->
            val casa = estatisticas.getOrPut(partida.casa) { intArrayOf(0, 0) }
            val fora = estatisticas.getOrPut(partida.fora) { intArrayOf(0, 0) }
            casa[0]++
            fora[0]++

            when {
                partida.golsCasa > partida.golsFora -> casa[1] += 3
                partida.golsCasa < partida.golsFora -> fora[1] += 3
                else -> {
                    casa[1]++
                    fora[1]++
                }
            }
        }

        return estatisticas.map { (nome, dados) ->
            JSONObject()
                .put("nome", nome)
                .put("jogos", dados[0])
                .put("pontos", dados[1])
        }
    }

    private fun formaRecente(
        nome: String,
        partidas: List<Partida>,
        clubes: List<JSONObject>
    ): Pair<Double, String> {

        val recentes = partidasDoTime(nome, partidas)
            .takeLast(5)
            .reversed()

        if (recentes.isEmpty()) {
            return 1.0 to "Sem histórico"
        }

        val mediaPontosLiga = clubes.mapNotNull {
            val jogos = it.optInt("jogos")
            if (jogos > 0) it.optDouble("pontos") / jogos
            else null
        }.average().takeIf { it.isFinite() && it > 0 }
            ?: 1.5

        var pontosPonderados = 0.0
        var pesoTotal = 0.0
        var saldoGols = 0.0
        var forma = ""

        recentes.forEachIndexed { indice, partida ->
            val peso = (5 - indice).toDouble()

            val emCasa = partida.casa.equals(nome, true)

            val golsFeitos = if (emCasa)
                partida.golsCasa else partida.golsFora

            val golsSofridos = if (emCasa)
                partida.golsFora else partida.golsCasa

            val pontos = when {
                golsFeitos > golsSofridos -> 3.0
                golsFeitos == golsSofridos -> 1.0
                else -> 0.0
            }

            val adversario = if (emCasa)
                partida.fora else partida.casa

            val dadosAdversario = clubes.firstOrNull {
                it.optString("nome").equals(adversario, true)
            }

            val jogosAdversario =
                dadosAdversario?.optInt("jogos") ?: 0

            val forcaAdversario = if (jogosAdversario > 0) {
                dadosAdversario!!.optDouble("pontos") /
                    jogosAdversario
            } else {
                mediaPontosLiga
            }

            val ajusteAdversario = (
                0.85 + 0.15 *
                    forcaAdversario / mediaPontosLiga
            ).coerceIn(0.85, 1.15)

            pontosPonderados += pontos * ajusteAdversario * peso
            pesoTotal += peso

            saldoGols += (golsFeitos - golsSofridos)

            forma += when {
                pontos == 3.0 -> "V"
                pontos == 1.0 -> "E"
                else -> "D"
            }
        }

        val pontosMedios = pontosPonderados / pesoTotal
        val saldoMedio = saldoGols / recentes.size

        val fator = (
            1.0 +
            (pontosMedios - 1.5) * 0.07 +
            saldoMedio * 0.035
        ).coerceIn(0.85, 1.15)

        return fator to forma
    }

    private fun fatorConfrontoDireto(
        nomeCasa: String,
        nomeFora: String,
        partidas: List<Partida>
    ): Double {
        val confrontos = partidas.filter { partida ->
            (partida.casa.equals(nomeCasa, true) &&
                partida.fora.equals(nomeFora, true)) ||
            (partida.casa.equals(nomeFora, true) &&
                partida.fora.equals(nomeCasa, true))
        }.takeLast(10)

        if (confrontos.isEmpty()) return 1.0

        var saldoPonderado = 0.0
        var pesoTotal = 0.0

        confrontos.forEachIndexed { indice, partida ->
            val peso = (indice + 1).toDouble()
            val casaEraMandante = partida.casa.equals(nomeCasa, true)
            val golsTimeCasa = if (casaEraMandante) partida.golsCasa else partida.golsFora
            val golsTimeFora = if (casaEraMandante) partida.golsFora else partida.golsCasa

            val resultado = when {
                golsTimeCasa > golsTimeFora -> 1.0
                golsTimeCasa < golsTimeFora -> -1.0
                else -> 0.0
            }

            saldoPonderado += resultado * peso
            pesoTotal += peso
        }

        val equilibrio = if (pesoTotal > 0.0) saldoPonderado / pesoTotal else 0.0
        return (1.0 + equilibrio * 0.035).coerceIn(0.965, 1.035)
    }

    private fun media(
        valores: List<Double>,
        padrao: Double
    ): Double {
        return valores.average()
            .takeIf { valores.isNotEmpty() && it.isFinite() }
            ?: padrao
    }

    // Modelo Elo experimental: usa somente partidas anteriores à data-alvo.
    // O empate é estimado pela frequência histórica anterior, suavizada para evitar extremos.
    fun probabilidadesEloHistorico(
        jogo: JSONObject,
        todosJogos: List<JSONObject>
    ): Probabilidades1X2? {
        val nomeCasa = jogo.optJSONObject("mandante")?.optString("nome", "").orEmpty()
        val nomeFora = jogo.optJSONObject("visitante")?.optString("nome", "").orEmpty()
        val dataAlvo = jogo.optString("data").take(10)
        if (nomeCasa.isBlank() || nomeFora.isBlank() || dataAlvo.isBlank()) return null

        val anteriores = partidasFinalizadas(todosJogos)
            .filter { it.data.take(10).isNotBlank() && it.data.take(10) < dataAlvo }
        if (anteriores.isEmpty()) return null

        val ratings = mutableMapOf<String, Double>()
        var empates = 0
        var total = 0
        val k = 20.0
        val vantagemMandante = 65.0

        anteriores.forEach { partida ->
            val ratingCasa = ratings.getOrPut(partida.casa.lowercase()) { 1500.0 }
            val ratingFora = ratings.getOrPut(partida.fora.lowercase()) { 1500.0 }
            val diferenca = ratingCasa + vantagemMandante - ratingFora
            val esperadoCasa = 1.0 / (1.0 + exp(-kotlin.math.ln(10.0) * diferenca / 400.0))
            val realCasa = when {
                partida.golsCasa > partida.golsFora -> 1.0
                partida.golsCasa == partida.golsFora -> 0.5
                else -> 0.0
            }
            val ajuste = k * (realCasa - esperadoCasa)
            ratings[partida.casa.lowercase()] = ratingCasa + ajuste
            ratings[partida.fora.lowercase()] = ratingFora - ajuste
            if (realCasa == 0.5) empates++
            total++
        }

        val ratingCasa = ratings[nomeCasa.lowercase()] ?: 1500.0
        val ratingFora = ratings[nomeFora.lowercase()] ?: 1500.0
        // Desfalques confirmados descontam forca so na janela da ausencia.
        val descontoCasa = Desfalques.descontoElo(nomeCasa, dataAlvo)
        val descontoFora = Desfalques.descontoElo(nomeFora, dataAlvo)
        val diferenca = (ratingCasa - descontoCasa) + vantagemMandante -
            (ratingFora - descontoFora)
        val esperadoCasa = 1.0 / (1.0 + exp(-kotlin.math.ln(10.0) * diferenca / 400.0))
        val taxaEmpate = (empates + 5.4) / (total + 20.0)
        val chanceDecisivaCasa = ((esperadoCasa - taxaEmpate / 2.0) / (1.0 - taxaEmpate))
            .coerceIn(0.0, 1.0)
        val casa = (1.0 - taxaEmpate) * chanceDecisivaCasa
        val fora = (1.0 - taxaEmpate) * (1.0 - chanceDecisivaCasa)
        return Probabilidades1X2(
            casa = casa * 100.0,
            empate = taxaEmpate * 100.0,
            fora = fora * 100.0,
            eloCasa = ratingCasa,
            eloFora = ratingFora
        )
    }

    // Reconstitui o contexto disponível antes da partida. Jogos do mesmo dia
    // são excluídos para evitar usar resultados que talvez tenham ocorrido depois.
    fun analisarHistorico(
        jogo: JSONObject,
        todosJogos: List<JSONObject>
    ): AnalisePalpite? {
        val dataAlvo = jogo.optString("data").take(10)
        if (dataAlvo.isBlank()) return null

        val anteriores = todosJogos.filter { partida ->
            val dataPartida = partida.optString("data").take(10)
            dataPartida.isNotBlank() && dataPartida < dataAlvo
        }

        val nomes = todosJogos.flatMap { partida ->
            listOf(
                partida.optJSONObject("mandante")?.optString("nome", "").orEmpty(),
                partida.optJSONObject("visitante")?.optString("nome", "").orEmpty()
            )
        }.filter { it.isNotBlank() }.distinct()

        val estatisticas = nomes.map { nome ->
            var jogosTime = 0
            var pontosTime = 0
            anteriores.forEach { partida ->
                val situacao = partida.optString("situacao").uppercase()
                val placar = partida.optJSONObject("placar")
                val casa = partida.optJSONObject("mandante")?.optString("nome", "").orEmpty()
                val fora = partida.optJSONObject("visitante")?.optString("nome", "").orEmpty()
                val gc = placar?.optInt("mandante", -1) ?: -1
                val gf = placar?.optInt("visitante", -1) ?: -1
                if (situacao in listOf("FINISHED", "FINALIZADO", "AWARDED") &&
                    gc >= 0 && gf >= 0 && (casa.equals(nome, true) || fora.equals(nome, true))
                ) {
                    jogosTime++
                    pontosTime += when {
                        casa.equals(nome, true) && gc > gf -> 3
                        fora.equals(nome, true) && gf > gc -> 3
                        gc == gf -> 1
                        else -> 0
                    }
                }
            }
            JSONObject().put("nome", nome).put("jogos", jogosTime).put("pontos", pontosTime)
        }

        return analisar(jogo, anteriores, estatisticas)
    }

    fun analisar(
        jogo: JSONObject,
        todosJogos: List<JSONObject>,
        clubes: List<JSONObject>
    ): AnalisePalpite? {

        val nomeCasa = jogo.optJSONObject("mandante")
            ?.optString("nome", "") ?: ""

        val nomeFora = jogo.optJSONObject("visitante")
            ?.optString("nome", "") ?: ""

        if (nomeCasa.isBlank() || nomeFora.isBlank()) {
            return null
        }

        val timeCasa = clubes.firstOrNull {
            it.optString("nome").equals(nomeCasa, true)
        } ?: return null

        val timeFora = clubes.firstOrNull {
            it.optString("nome").equals(nomeFora, true)
        } ?: return null

        // Limita toda a base à data anterior ao jogo previsto.
        // Isso impede vazamento de resultados futuros ao combinar várias temporadas.
        val dataAlvo = jogo.optString("data").take(10)
        if (dataAlvo.isBlank()) return null

        // Elo passa a ser o modelo principal de resultado 1X2.
        // Considera apenas partidas finalizadas anteriores à data-alvo.
        val probabilidadesElo = probabilidadesEloHistorico(jogo, todosJogos)
            ?: return null

        val partidas = partidasFinalizadas(todosJogos)
            .filter { it.data.take(10).isNotBlank() && it.data.take(10) < dataAlvo }

        if (partidas.isEmpty()) return null

        // Força e forma dos adversários calculadas no corte temporal da partida.
        val clubesHistoricos = estatisticasHistoricas(partidas)

        val jogosCasa = partidasDoTime(nomeCasa, partidas)
            .filter { it.casa.equals(nomeCasa, true) }

        val jogosFora = partidasDoTime(nomeFora, partidas)
            .filter { it.fora.equals(nomeFora, true) }

        val jogosLigaCasa = partidas.map { it.golsCasa }
        val jogosLigaFora = partidas.map { it.golsFora }

        val mediaLigaCasa = media(
            jogosLigaCasa.map { it.toDouble() },
            1.35
        )

        val mediaLigaFora = media(
            jogosLigaFora.map { it.toDouble() },
            1.10
        )

        fun golsPorJogo(
            lista: List<Partida>,
            nome: String,
            feitos: Boolean
        ): Double {
            if (lista.isEmpty()) return 0.0

            val recentes = lista.takeLast(8)
            var somaPonderada = 0.0
            var pesoTotal = 0.0

            recentes.forEachIndexed { indice, partida ->
                val gols = when {
                    partida.casa.equals(nome, true) ->
                        if (feitos) partida.golsCasa else partida.golsFora
                    else ->
                        if (feitos) partida.golsFora else partida.golsCasa
                }
                val peso = (indice + 1).toDouble()
                somaPonderada += gols * peso
                pesoTotal += peso
            }

            return if (pesoTotal > 0.0) somaPonderada / pesoTotal else 0.0
        }

        // Amostras pequenas recebem ajuste em direção à média da liga.
        // Isso evita que um ou dois jogos distorçam a previsão.
        fun ajustarPelaAmostra(
            observado: Double,
            referencia: Double,
            quantidade: Int
        ): Double {
            val confiabilidade = quantidade.toDouble() / (quantidade + 4.0)
            return referencia + (observado - referencia) * confiabilidade
        }

        val ataqueCasaBruto = if (jogosCasa.isNotEmpty())
            golsPorJogo(jogosCasa, nomeCasa, true)
        else mediaLigaCasa

        val defesaCasaBruta = if (jogosCasa.isNotEmpty())
            golsPorJogo(jogosCasa, nomeCasa, false)
        else mediaLigaFora

        val ataqueForaBruto = if (jogosFora.isNotEmpty())
            golsPorJogo(jogosFora, nomeFora, true)
        else mediaLigaFora

        val defesaForaBruta = if (jogosFora.isNotEmpty())
            golsPorJogo(jogosFora, nomeFora, false)
        else mediaLigaCasa

        val ataqueCasa = ajustarPelaAmostra(ataqueCasaBruto, mediaLigaCasa, jogosCasa.size)
        val defesaCasa = ajustarPelaAmostra(defesaCasaBruta, mediaLigaFora, jogosCasa.size)
        val ataqueFora = ajustarPelaAmostra(ataqueForaBruto, mediaLigaFora, jogosFora.size)
        val defesaFora = ajustarPelaAmostra(defesaForaBruta, mediaLigaCasa, jogosFora.size)

        val fatorAtaqueCasa =
            (ataqueCasa / mediaLigaCasa).coerceIn(0.35, 2.5)

        val fatorDefesaFora =
            (defesaFora / mediaLigaCasa).coerceIn(0.35, 2.5)

        val fatorAtaqueFora =
            (ataqueFora / mediaLigaFora).coerceIn(0.35, 2.5)

        val fatorDefesaCasa =
            (defesaCasa / mediaLigaFora).coerceIn(0.35, 2.5)

        val (formaFatorCasa, formaCasa) =
            formaRecente(nomeCasa, partidas, clubesHistoricos)

        val (formaFatorFora, formaFora) =
            formaRecente(nomeFora, partidas, clubesHistoricos)

        val fatorConfronto = fatorConfrontoDireto(
            nomeCasa,
            nomeFora,
            partidas
        )

        val esperadoCasa = (
            mediaLigaCasa *
            sqrt(fatorAtaqueCasa * fatorDefesaFora) *
            formaFatorCasa *
            fatorConfronto *
            1.0
        ).coerceIn(0.15, 3.8)

        val esperadoFora = (
            mediaLigaFora *
            sqrt(fatorAtaqueFora * fatorDefesaCasa) *
            formaFatorFora *
            (2.0 - fatorConfronto) *
            1.0
        ).coerceIn(0.15, 3.8)

        // O resultado principal vem do Elo. O placar é escolhido pelo Poisson,
        // mas condicionado ao mesmo resultado para nunca exibir 1x1 quando
        // o próprio motor aponta vitória de casa ou de fora.
        val resultadoAlvo = when {
            probabilidadesElo.casa >= probabilidadesElo.empate &&
                probabilidadesElo.casa >= probabilidadesElo.fora -> "CASA"
            probabilidadesElo.empate >= probabilidadesElo.fora -> "EMPATE"
            else -> "FORA"
        }

        var melhorChance = -1.0
        var placarPrevistoCasa = 0
        var placarPrevistoFora = 0

        for (gCasa in 0..8) {
            for (gFora in 0..8) {
                val chance = poisson(esperadoCasa, gCasa) *
                    poisson(esperadoFora, gFora)

                val resultadoPlacar = when {
                    gCasa > gFora -> "CASA"
                    gCasa == gFora -> "EMPATE"
                    else -> "FORA"
                }

                if (resultadoPlacar == resultadoAlvo && chance > melhorChance) {
                    melhorChance = chance
                    placarPrevistoCasa = gCasa
                    placarPrevistoFora = gFora
                }
            }
        }

        if (melhorChance < 0.0) return null

        // Mantém as probabilidades completas para decidir o 1X2.
        // O arredondamento acontece apenas nos valores exibidos/salvos como inteiros.
        // Probabilidades oficiais do motor: Elo.
        // Poisson permanece como estimador de placar, não do resultado 1X2.
        val probCasaExata = probabilidadesElo.casa
        val probEmpateExata = probabilidadesElo.empate
        val probForaExata = probabilidadesElo.fora

        val pCasa = probCasaExata.roundToInt()
        val pEmpate = probEmpateExata.roundToInt()
        val pFora = 100 - pCasa - pEmpate

        return AnalisePalpite(
            probCasa = pCasa,
            probEmpate = pEmpate,
            probFora = pFora,
            placarCasa = placarPrevistoCasa,
            placarFora = placarPrevistoFora,
            formaCasa = formaCasa,
            formaFora = formaFora,
            probCasaExata = probCasaExata,
            probEmpateExata = probEmpateExata,
            probForaExata = probForaExata,
            golsEsperadosCasa = esperadoCasa,
            golsEsperadosFora = esperadoFora,
            ajustesDesfalques = (Desfalques.ativos(nomeCasa, dataAlvo) +
                Desfalques.ativos(nomeFora, dataAlvo)).map { it.descricao() },
            eloCasa = probabilidadesElo.eloCasa,
            eloFora = probabilidadesElo.eloFora
        )
    }
}

// ---------------------------------------------------------------------
// Fallback da tabela pelo Firestore (19/12/2026)
//
// A lista de jogos das telas vem da football-data via Worker. Quando a
// CBF já divulgou a tabela mas a football-data ainda não publicou a
// temporada (404 no Worker), o app lê os jogos importados em
// seasons/{season}/matches e monta a MESMA estrutura que as telas
// consomem do Worker ({jogos: [...]} / {classificacao: [...]}), para
// tabela, palpites e previsões prontas funcionarem na pré-temporada.
// O mapeamento é puro (JSONObject -> JSONObject) e testado em
// tests/MotorPalpitesTest.kt; a leitura do Firestore fica em
// DadosBrasileirao. Nada aqui inventa horário, estádio ou placar:
// data provisória continua só a data-base da rodada (yyyy-MM-dd).
// ---------------------------------------------------------------------
object TabelaFirestore {

    /**
     * Candidatos ao fallback: 404 legítimo, resposta 200 sem
     * jogos/clubes ou erro 5xx do fornecedor (em 01/01/2027 a
     * football-data respondeu HTTP 500 para a classificação 2027 em
     * vez de 404/vazio). O 5xx só vira tabela zerada se
     * [emPreTemporada] provar que nenhum jogo foi disputado; fora da
     * pré-temporada o erro continua erro, sem mascarar falha real.
     */
    fun deveUsarFallback(codigoHttp: Int, totalItens: Int?): Boolean =
        codigoHttp == 404 ||
            (codigoHttp in 200..299 && (totalItens ?: 0) == 0) ||
            codigoHttp in 500..599

    /**
     * Pré-temporada comprovada pelos documentos importados: existe
     * tabela, nenhum jogo tem placar/situação de disputado e a
     * primeira data-base ainda está no futuro. Sem essa prova, um
     * erro do fornecedor nunca vira classificação zerada.
     */
    fun emPreTemporada(documentos: List<JSONObject>, hoje: String): Boolean {
        val jogos = documentos.mapNotNull { jogoParaTela(it, 0) }
        if (jogos.isEmpty()) return false
        val nenhumDisputado = jogos.all { jogo ->
            val situacao = jogo.optString("situacao", "SCHEDULED")
            val placar = jogo.optJSONObject("placar")
            situacao in setOf("SCHEDULED", "TIMED", "POSTPONED") &&
                (placar == null ||
                    (placar.isNull("mandante") && placar.isNull("visitante")))
        }
        if (!nenhumDisputado) return false
        val primeiraData = jogos.minOf { it.optString("data").take(10) }
        return primeiraData > hoje
    }

    private fun textoOuNulo(valor: Any?): String? =
        (valor as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun numeroOuNulo(valor: Any?): Int? = (valor as? Number)?.toInt()

    /**
     * Converte um documento de seasons/{season}/matches no formato de
     * jogo que as telas consomem. Documento inválido (sem rodada
     * 1..38, sem mandante/visitante ou sem data) devolve null e fica
     * fora da lista — nunca vira jogo inventado.
     */
    fun jogoParaTela(documento: JSONObject, season: Int): JSONObject? {
        val rodada = documento.optInt("round", 0)
        if (rodada !in 1..38) return null
        val mandante = documento.optJSONObject("mandante")
            ?.optString("nome")?.trim().orEmpty()
        val visitante = documento.optJSONObject("visitante")
            ?.optString("nome")?.trim().orEmpty()
        if (mandante.isEmpty() || visitante.isEmpty()) return null
        val data = documento.optString("data").trim()
        if (data.length < 10) return null
        val placar = documento.optJSONObject("placar")
        val id = textoOuNulo(documento.opt("matchId"))
            ?: textoOuNulo(documento.opt("documentId"))
            ?: "firestore_${rodada}_${data}_${mandante}_$visitante"
        return JSONObject().apply {
            put("id", id)
            put("temporada", season)
            put("rodada", rodada)
            put("data", data)
            put("dataProvisoria", documento.optBoolean("dataProvisoria", false))
            put("situacao", documento.optString("situacao", "SCHEDULED")
                .ifBlank { "SCHEDULED" })
            put("mandante", JSONObject().apply {
                put("nome", mandante)
                put("escudo", JSONObject.NULL)
            })
            put("visitante", JSONObject().apply {
                put("nome", visitante)
                put("escudo", JSONObject.NULL)
            })
            put("placar", JSONObject().apply {
                put("mandante", numeroOuNulo(placar?.opt("mandante"))
                    ?: JSONObject.NULL)
                put("visitante", numeroOuNulo(placar?.opt("visitante"))
                    ?: JSONObject.NULL)
            })
            put("vencedor", textoOuNulo(documento.opt("vencedor"))
                ?: JSONObject.NULL)
            put("fonte", "firestore-cbf")
        }
    }

    /** Payload {jogos: [...]} ordenado por rodada/data, sem duplicados. */
    fun montarJogos(documentos: List<JSONObject>, season: Int): JSONObject {
        val vistos = mutableSetOf<String>()
        val jogos = documentos
            .mapNotNull { jogoParaTela(it, season) }
            .filter { vistos.add(it.optString("id")) }
            .sortedWith(compareBy(
                { it.optInt("rodada") },
                { it.optString("data") },
                { it.optString("id") }
            ))
        return JSONObject().apply {
            put("temporada", season)
            put("totalJogos", jogos.size)
            put("fonte", "firestore-cbf")
            put("jogos", org.json.JSONArray().apply {
                jogos.forEach { put(it) }
            })
        }
    }

    /**
     * Classificação zerada da pré-temporada a partir dos clubes da
     * tabela importada: antes da bola rolar, tudo zero é a verdade.
     * Ordem alfabética só para exibição estável.
     */
    fun montarClassificacaoZerada(
        documentos: List<JSONObject>,
        season: Int
    ): JSONObject {
        val clubes = sortedSetOf<String>()
        documentos.forEach { documento ->
            documento.optJSONObject("mandante")?.optString("nome")
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { clubes.add(it) }
            documento.optJSONObject("visitante")?.optString("nome")
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { clubes.add(it) }
        }
        val primeiraData = documentos
            .mapNotNull { jogoParaTela(it, season) }
            .minOfOrNull { it.optString("data").take(10) }
        return JSONObject().apply {
            put("temporada", season)
            put("totalClubes", clubes.size)
            put("fonte", "firestore-cbf")
            put("preTemporada", true)
            put("inicioTemporada", primeiraData ?: JSONObject.NULL)
            put("classificacao", org.json.JSONArray().apply {
                clubes.forEachIndexed { indice, nome ->
                    put(JSONObject().apply {
                        put("posicao", indice + 1)
                        put("nome", nome)
                        put("escudo", JSONObject.NULL)
                        put("jogos", 0)
                        put("vitorias", 0)
                        put("empates", 0)
                        put("derrotas", 0)
                        put("golsPro", 0)
                        put("golsContra", 0)
                        put("saldo", 0)
                        put("pontos", 0)
                        put("forma", JSONObject.NULL)
                    })
                }
            })
        }
    }
}
