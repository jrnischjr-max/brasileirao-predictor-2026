package br.com.jrnischjr.brasileiraopredictor

import org.json.JSONObject
import kotlin.math.abs

// Testes do motor de palpites (Fase 1 do plano Profeta).
// main() simples, sem JUnit: falha = excecao = exit != 0 barra a CI.
// O teste observa o motor; nao calibra parametro nenhum.

private var verificacoes = 0

private fun ok(condicao: Boolean, mensagem: String) {
    verificacoes++
    if (!condicao) throw AssertionError("FALHOU: $mensagem")
}

private fun perto(valor: Double, esperado: Double, tolerancia: Double, mensagem: String) {
    ok(abs(valor - esperado) <= tolerancia, "$mensagem (valor=$valor esperado=$esperado)")
}

private fun jogo(
    casa: String,
    fora: String,
    golsCasa: Int,
    golsFora: Int,
    data: String,
    situacao: String = "FINISHED"
): JSONObject = JSONObject()
    .put("mandante", JSONObject().put("nome", casa))
    .put("visitante", JSONObject().put("nome", fora))
    .put("placar", JSONObject().put("mandante", golsCasa).put("visitante", golsFora))
    .put("situacao", situacao)
    .put("data", data)

private fun alvo(casa: String, fora: String, data: String): JSONObject = JSONObject()
    .put("mandante", JSONObject().put("nome", casa))
    .put("visitante", JSONObject().put("nome", fora))
    .put("data", data)

// Historico deterministico: Forte vence quase tudo, Fraco perde quase tudo,
// Medio fica no meio. Datas crescentes em 2026, alvo em 2027.
private fun historico(): List<JSONObject> {
    val jogos = mutableListOf<JSONObject>()
    var dia = 1
    fun data(): String = "2026-03-%02d".format(dia++)
    repeat(6) { jogos += jogo("Forte", "Fraco", 3, 0, data()) }
    repeat(6) { jogos += jogo("Fraco", "Forte", 0, 2, data()) }
    repeat(4) { jogos += jogo("Forte", "Medio", 2, 1, data()) }
    repeat(4) { jogos += jogo("Medio", "Fraco", 2, 0, data()) }
    repeat(4) { jogos += jogo("Medio", "Medio B", 1, 1, data()) }
    return jogos
}

fun main() {
    // --- Dixon-Coles / Poisson ---
    val dc = MotorPalpites.probabilidadesDixonColes(1.35, 1.10, -0.10)
    perto(dc.casa + dc.empate + dc.fora, 100.0, 0.001, "Dixon-Coles soma 100")
    ok(dc.casa > dc.fora, "media maior em casa da probabilidade maior ao mandante")
    ok(dc.empate in 15.0..40.0, "empate Dixon-Coles em faixa plausivel (${dc.empate})")

    val dcRhoZero = MotorPalpites.probabilidadesDixonColes(1.35, 1.10, 0.0)
    ok(dc.empate > dcRhoZero.empate, "rho negativo aumenta o empate (placares baixos)")

    val dcIguais = MotorPalpites.probabilidadesDixonColes(1.20, 1.20, -0.10)
    perto(dcIguais.casa, dcIguais.fora, 0.001, "medias iguais dao probabilidades iguais")

    // --- Fator mandante (experimento) ---
    val semFator = MotorPalpites.probabilidadesComFatorMandante(1.35, 1.10, 1.0)
    val comFator = MotorPalpites.probabilidadesComFatorMandante(1.35, 1.10, 1.25)
    perto(comFator.casa + comFator.empate + comFator.fora, 100.0, 0.001, "fator mandante soma 100")
    ok(comFator.casa > semFator.casa, "fator mandante > 1 aumenta a chance do mandante")
    ok(comFator.fora < semFator.fora, "fator mandante > 1 reduz a chance do visitante")

    // --- Elo historico ---
    val hist = historico()
    val eloForte = MotorPalpites.probabilidadesEloHistorico(alvo("Forte", "Fraco", "2027-01-27"), hist)
    ok(eloForte != null, "Elo com historico retorna probabilidades")
    perto(eloForte!!.casa + eloForte.empate + eloForte.fora, 100.0, 0.001, "Elo soma 100")
    ok(eloForte.casa > eloForte.fora, "time mais forte tem probabilidade maior")
    ok(eloForte.casa > 50.0, "Forte em casa contra Fraco passa de 50% (${eloForte.casa})")
    ok(eloForte.empate in 5.0..40.0, "empate Elo em faixa plausivel (${eloForte.empate})")

    val eloInvertido = MotorPalpites.probabilidadesEloHistorico(alvo("Fraco", "Forte", "2027-01-27"), hist)!!
    ok(eloInvertido.fora > eloInvertido.casa, "invertendo o mando, o Forte continua favorito fora")
    ok(eloForte.casa > eloInvertido.fora, "mando de campo ajuda: Forte em casa > Forte fora")

    // Amostra vazia / invalida: nao quebra nem inventa confianca
    ok(MotorPalpites.probabilidadesEloHistorico(alvo("Forte", "Fraco", "2027-01-27"), emptyList()) == null,
        "sem historico, Elo retorna null")
    ok(MotorPalpites.probabilidadesEloHistorico(alvo("Forte", "Fraco", ""), hist) == null,
        "sem data-alvo, Elo retorna null")
    ok(MotorPalpites.probabilidadesEloHistorico(alvo("", "Fraco", "2027-01-27"), hist) == null,
        "sem nome do mandante, Elo retorna null")

    // Time recem-promovido, sem historico na base: entra no rating padrao,
    // sem probabilidade extrema inventada.
    val eloPromovido = MotorPalpites.probabilidadesEloHistorico(alvo("Promovido", "Medio", "2027-01-27"), hist)!!
    perto(eloPromovido.casa + eloPromovido.empate + eloPromovido.fora, 100.0, 0.001, "promovido soma 100")
    ok(eloPromovido.casa in 20.0..75.0, "promovido sem historico nao ganha confianca extrema (${eloPromovido.casa})")

    // Sem vazamento do futuro: jogo depois da data-alvo nao muda a probabilidade
    val comFuturo = hist + jogo("Fraco", "Forte", 5, 0, "2027-06-01")
    val eloComFuturo = MotorPalpites.probabilidadesEloHistorico(alvo("Forte", "Fraco", "2027-01-27"), comFuturo)!!
    perto(eloComFuturo.casa, eloForte.casa, 0.0001, "resultado futuro nao vaza para o palpite")

    // Jogo do mesmo dia tambem fica fora (pode ter acontecido depois)
    val comMesmoDia = hist + jogo("Fraco", "Forte", 5, 0, "2027-01-27")
    val eloMesmoDia = MotorPalpites.probabilidadesEloHistorico(alvo("Forte", "Fraco", "2027-01-27"), comMesmoDia)!!
    perto(eloMesmoDia.casa, eloForte.casa, 0.0001, "jogo do mesmo dia nao entra na base")

    // Jogo nao finalizado e jogo sem placar sao ignorados
    val comRuido = hist +
        jogo("Fraco", "Forte", 5, 0, "2026-04-01", situacao = "SCHEDULED") +
        JSONObject()
            .put("mandante", JSONObject().put("nome", "Fraco"))
            .put("visitante", JSONObject().put("nome", "Forte"))
            .put("situacao", "FINISHED")
            .put("data", "2026-04-02")
    val eloRuido = MotorPalpites.probabilidadesEloHistorico(alvo("Forte", "Fraco", "2027-01-27"), comRuido)!!
    perto(eloRuido.casa, eloForte.casa, 0.0001, "jogo agendado/sem placar nao altera o Elo")

    // --- Analise completa ---
    val analise = MotorPalpites.analisarHistorico(alvo("Forte", "Fraco", "2027-01-27"), hist)
    ok(analise != null, "analise completa retorna resultado")
    ok(analise!!.probCasa + analise.probEmpate + analise.probFora == 100, "probabilidades exibidas somam 100")
    ok(analise.probCasa > analise.probFora, "analise aponta o Forte favorito")
    ok(analise.placarCasa > analise.placarFora, "placar previsto coerente com o resultado apontado")
    ok(analise.golsEsperadosCasa in 0.15..3.8, "gols esperados casa dentro do teto do motor")
    ok(analise.golsEsperadosFora in 0.15..3.8, "gols esperados fora dentro do teto do motor")
    ok(analise.formaCasa.isNotBlank() && analise.formaFora.isNotBlank(), "forma recente preenchida")
    perto(analise.probCasaExata, eloForte.casa, 0.0001, "probabilidade oficial da analise e a do Elo")

    ok(MotorPalpites.analisarHistorico(alvo("Forte", "Fraco", "2027-01-27"), emptyList()) == null,
        "analise sem historico retorna null, nao inventa palpite")
    ok(MotorPalpites.analisarHistorico(alvo("Forte", "Fraco", ""), hist) == null,
        "analise sem data retorna null")

    // Determinismo: mesma entrada, mesmo palpite
    val analise2 = MotorPalpites.analisarHistorico(alvo("Forte", "Fraco", "2027-01-27"), hist)!!
    ok(analise2.probCasaExata == analise.probCasaExata && analise2.placarCasa == analise.placarCasa,
        "motor deterministico para a mesma entrada")


    // --- Desfalques confirmados: Jorginho (Flamengo) ate 15/04/2027 ---
    val histFla = historico().map {
        val nome = it.getJSONObject("mandante").getString("nome")
        val nomeFora = it.getJSONObject("visitante").getString("nome")
        jogo(
            if (nome == "Forte") "Flamengo" else nome,
            if (nomeFora == "Forte") "Flamengo" else nomeFora,
            it.getJSONObject("placar").getInt("mandante"),
            it.getJSONObject("placar").getInt("visitante"),
            it.getString("data")
        )
    }
    ok(Desfalques.ativos("Flamengo", "2027-02-01").any { it.jogador == "Jorginho" },
        "Jorginho ativo em fev/2027")
    ok(Desfalques.ativos("Flamengo", "2027-04-14").isNotEmpty(),
        "desfalque vale ate a vespera do retorno")
    ok(Desfalques.ativos("Flamengo", "2027-04-15").isEmpty(),
        "desconto some no retorno previsto 15/04/2027")
    ok(Desfalques.ativos("Flamengo", "2027-05-01").isEmpty(),
        "desconto nao volta depois da janela")
    ok(Desfalques.descontoElo("Fraco", "2027-02-01") == 0.0,
        "clube sem desfalque nao recebe desconto")

    // Mesmo confronto, com e sem janela: probabilidade menor com desfalque.
    val comDesfalque = MotorPalpites.probabilidadesEloHistorico(
        alvo("Flamengo", "Fraco", "2027-02-01"), histFla)!!
    val semDesfalque = MotorPalpites.probabilidadesEloHistorico(
        alvo("Flamengo", "Fraco", "2027-05-01"), histFla)!!
    ok(comDesfalque.casa < semDesfalque.casa,
        "Flamengo sem Jorginho tem probabilidade menor (${comDesfalque.casa} < ${semDesfalque.casa})")
    perto(comDesfalque.casa + comDesfalque.empate + comDesfalque.fora, 100.0, 0.001,
        "com desfalque soma 100")
    perto(semDesfalque.casa + semDesfalque.empate + semDesfalque.fora, 100.0, 0.001,
        "sem desfalque soma 100")

    // Analise identifica o ajuste; depois da janela, nenhum ajuste.
    val analiseFla = MotorPalpites.analisarHistorico(alvo("Flamengo", "Fraco", "2027-02-01"), histFla)!!
    ok(analiseFla.ajustesDesfalques.any { it.contains("Jorginho") },
        "analise mostra o ajuste do Jorginho")
    ok(analiseFla.probCasa + analiseFla.probEmpate + analiseFla.probFora == 100,
        "analise com desfalque soma 100")
    val analiseDepois = MotorPalpites.analisarHistorico(alvo("Flamengo", "Fraco", "2027-05-01"), histFla)!!
    ok(analiseDepois.ajustesDesfalques.isEmpty(),
        "depois do retorno nao ha ajuste na analise")
    ok(analiseDepois.probCasaExata > analiseFla.probCasaExata,
        "probabilidade volta a subir apos o retorno")

    // ---------------------------------------------------------------
    // Fallback da tabela pelo Firestore (19/12/2026): mapeamento dos
    // documentos seasons/2027/matches para o formato das telas.
    // ---------------------------------------------------------------
    ok(TabelaFirestore.deveUsarFallback(404, null),
        "404 da football-data usa fallback")
    ok(TabelaFirestore.deveUsarFallback(200, 0),
        "200 sem jogos usa fallback")
    ok(!TabelaFirestore.deveUsarFallback(200, 380),
        "200 com jogos nao usa fallback")
    ok(TabelaFirestore.deveUsarFallback(500, null),
        "erro 500 do fornecedor e candidato ao fallback")
    ok(!TabelaFirestore.deveUsarFallback(403, null),
        "erro 403 nao usa fallback")

    fun docFirestore(
        matchId: String, rodada: Int, casa: String, fora: String,
        data: String
    ): JSONObject = JSONObject()
        .put("matchId", matchId)
        .put("round", rodada)
        .put("data", data)
        .put("dataProvisoria", true)
        .put("situacao", "SCHEDULED")
        .put("mandante", JSONObject().put("nome", casa))
        .put("visitante", JSONObject().put("nome", fora))
        .put("placar", JSONObject()
            .put("mandante", JSONObject.NULL)
            .put("visitante", JSONObject.NULL))

    val estreia = TabelaFirestore.jogoParaTela(
        docFirestore("cbf-2027-r01-vila-nova-vs-flamengo", 1,
            "Vila Nova", "Flamengo", "2027-01-27"), 2027)!!
    ok(estreia.optInt("temporada") == 2027, "fallback marca temporada")
    ok(estreia.optInt("rodada") == 1, "fallback marca rodada")
    ok(estreia.optString("data") == "2027-01-27",
        "fallback mantem data-base sem inventar horario")
    ok(estreia.optJSONObject("mandante")?.optString("nome") == "Vila Nova",
        "fallback mantem mandante")
    ok(estreia.optJSONObject("placar")?.isNull("mandante") == true,
        "fallback mantem placar nulo")

    ok(TabelaFirestore.jogoParaTela(
        docFirestore("x", 39, "A", "B", "2027-01-27"), 2027) == null,
        "rodada fora de 1..38 fica fora")
    ok(TabelaFirestore.jogoParaTela(
        docFirestore("x", 1, "", "B", "2027-01-27"), 2027) == null,
        "sem mandante fica fora")
    ok(TabelaFirestore.jogoParaTela(
        docFirestore("x", 1, "A", "B", ""), 2027) == null,
        "sem data fica fora")

    val docs = listOf(
        docFirestore("r2", 2, "Flamengo", "Athletico", "2027-02-03"),
        docFirestore("r1", 1, "Vila Nova", "Flamengo", "2027-01-27"),
        docFirestore("r1", 1, "Vila Nova", "Flamengo", "2027-01-27")
    )
    val payload = TabelaFirestore.montarJogos(docs, 2027)
    ok(payload.optInt("totalJogos") == 2, "montarJogos deduplica")
    ok(payload.optJSONArray("jogos")?.optJSONObject(0)
        ?.optInt("rodada") == 1, "montarJogos ordena por rodada")

    val tabela = TabelaFirestore.montarClassificacaoZerada(docs, 2027)
    ok(tabela.optInt("totalClubes") == 3,
        "classificacao zerada junta os clubes da tabela")
    val primeiro = tabela.optJSONArray("classificacao")?.optJSONObject(0)
    ok(primeiro?.optInt("pontos") == 0 && primeiro.optInt("jogos") == 0,
        "classificacao da pre-temporada nasce zerada")
    ok(tabela.optBoolean("preTemporada"),
        "classificacao zerada se declara pre-temporada")
    ok(tabela.optString("inicioTemporada") == "2027-01-27",
        "classificacao zerada traz a data de estreia")

    // O 5xx so vira tabela zerada com pre-temporada comprovada:
    // tabela importada, nenhum jogo disputado e estreia no futuro.
    ok(TabelaFirestore.emPreTemporada(docs, "2027-01-01"),
        "pre-temporada comprovada antes da estreia")
    ok(!TabelaFirestore.emPreTemporada(docs, "2027-01-27"),
        "no dia da estreia nao e mais pre-temporada")
    ok(!TabelaFirestore.emPreTemporada(emptyList(), "2027-01-01"),
        "sem tabela importada nao ha prova de pre-temporada")
    val docDisputado = docFirestore("r1", 1, "Vila Nova", "Flamengo",
        "2027-01-27")
        .put("situacao", "FINISHED")
        .put("placar", JSONObject().put("mandante", 0).put("visitante", 2))
    ok(!TabelaFirestore.emPreTemporada(listOf(docDisputado), "2027-01-01"),
        "jogo disputado derruba a prova de pre-temporada")

    // Escala da previsao pronta: documento grava fracao 0-1, app usa
    // percentual 0-100 (bug Build 35: 0/0/100 com placar 2x1).
    val athleticoSantos = PrevisaoPronta.converterProbs(
        0.4127, 0.2664, 0.3210)
    ok(athleticoSantos.casaInt == 41 &&
        athleticoSantos.empateInt == 27 &&
        athleticoSantos.foraInt == 32,
        "previsao pronta Athletico x Santos vira 41/27/32")
    ok(athleticoSantos.casaInt + athleticoSantos.empateInt +
        athleticoSantos.foraInt == 100,
        "previsao pronta inteiros somam 100")
    ok(kotlin.math.abs(athleticoSantos.exatas.casa - 41.27) < 0.001 &&
        kotlin.math.abs(athleticoSantos.exatas.fora - 32.10) < 0.001,
        "previsao pronta exatas em percentual")

    val vilaFlamengo = PrevisaoPronta.converterProbs(
        0.1656, 0.2664, 0.5681)
    ok(vilaFlamengo.casaInt == 17 &&
        vilaFlamengo.empateInt == 27 &&
        vilaFlamengo.foraInt == 56,
        "previsao pronta Vila Nova x Flamengo vira 17/27/56")
    ok(vilaFlamengo.casaInt + vilaFlamengo.empateInt +
        vilaFlamengo.foraInt == 100,
        "previsao pronta Vila x Flamengo soma 100")

    // Resumo "Por que esse palpite?" + forma do snapshot (19/12/2026).
    // Ultimos 5 do Athletico no fim de 2026 (cronologico):
    // D D V D E -> exibido do mais recente: E D V D D.
    ok(ResumoPalpite.formaDeUltimosJogos(listOf(
        1 to 3, 1 to 2, 4 to 2, 0 to 3, 1 to 1)) == "EDVDD",
        "forma do snapshot Athletico vira EDVDD")
    ok(ResumoPalpite.formaDeUltimosJogos(emptyList()) == "Sem histórico",
        "forma vazia continua sem historico")

    val analiseAthletico = AnalisePalpite(
        probCasa = 41, probEmpate = 27, probFora = 32,
        placarCasa = 2, placarFora = 1,
        formaCasa = "EDVDD", formaFora = "VVEDV",
        probCasaExata = 41.27, probEmpateExata = 26.64,
        probForaExata = 32.10,
        golsEsperadosCasa = 1.45, golsEsperadosFora = 1.88,
        eloCasa = 1524.0, eloFora = 1510.0
    )
    val resumoAthletico = ResumoPalpite.gerar(
        "Athletico Paranaense", "Santos", analiseAthletico)
    ok(resumoAthletico.any { it.contains("1524") && it.contains("1510") },
        "resumo cita o Elo dos dois times")
    ok(resumoAthletico.any { it.contains("Mando de campo") },
        "resumo cita o mando")
    ok(resumoAthletico.any {
        it.contains("1,45") && it.contains("1,88") &&
            it.contains("2 x 1") },
        "resumo liga gols esperados ao placar")
    ok(resumoAthletico.any { it.contains("EDVDD") },
        "resumo cita a forma recente")

    // Vila Nova sem rating na base + Jorginho fora, palpite pronto
    // (desfalque ainda nao descontado nas probs gravadas).
    val analiseVila = AnalisePalpite(
        probCasa = 17, probEmpate = 27, probFora = 56,
        placarCasa = 1, placarFora = 2,
        formaCasa = "Sem histórico", formaFora = "VVVVV",
        probCasaExata = 16.56, probEmpateExata = 26.64,
        probForaExata = 56.81,
        golsEsperadosCasa = 0.92, golsEsperadosFora = 1.71,
        ajustesDesfalques = listOf(
            Desfalques.ativos("Flamengo", "2027-01-27")
                .first().descricao()),
        eloCasa = null, eloFora = 1713.0,
        desfalquesJaDescontados = false
    )
    val resumoVila = ResumoPalpite.gerar(
        "Vila Nova", "Flamengo", analiseVila)
    ok(resumoVila.any {
        it.contains("Vila Nova") && it.contains("1713") },
        "resumo avisa time sem historico e cita Elo do Flamengo")
    ok(resumoVila.any { it.contains("ainda não foi") },
        "resumo avisa desfalque nao descontado no palpite pronto")
    ok(analiseVila.ajustesDesfalques.first().contains("Jorginho"),
        "desfalque do Jorginho ativo na estreia")

    println("MotorPalpitesTest: $verificacoes verificacoes OK")
}
