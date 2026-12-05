package br.com.jrnischjr.brasileiraopredictor

/**
 * Única fonte de verdade da edição ativa do app (contrato único de
 * temporada — ver docs/CONTRATO_TEMPORADA_2027.md).
 *
 * Toda tela, serviço e cache lê a temporada daqui. Nenhum outro ponto
 * do código contém o literal 2026 ou 2027 como temporada, e a temporada
 * nunca é inferida do ano corrente do relógio.
 *
 * A edição 2026 continua existindo como laboratório (dados preservados
 * em `seasons/2026/` e `rankings/2026`), mas o app ativo é a edição
 * 2027. A troca entre edições é uma mudança de configuração aqui —
 * nunca uma busca-e-substituição no código.
 */
object EditionConfig {

    /** Identificador estável da competição (football-data.org: BSA). */
    const val COMPETITION_ID = "brasileirao-serie-a"

    /** Temporada ativa da edição. */
    const val SEASON = 2027

    /** Identificador da edição: `{competitionId}-{season}`. */
    const val EDITION_ID = "brasileirao-serie-a-2027"

    /** Nome exibido da edição. */
    const val DISPLAY_NAME = "Brasileirão, o Profeta 2027"

    // Laboratório 2026 — edição anterior, só para referência.
    // Os dados de 2026 nunca são lidos como se fossem da edição ativa.
    const val LAB_SEASON = 2026
    const val LAB_EDITION_ID = "brasileirao-serie-a-2026"

    /** Identificador da edição de uma temporada: `{competitionId}-{season}`. */
    fun editionIdFor(season: Int): String = "$COMPETITION_ID-$season"
}
