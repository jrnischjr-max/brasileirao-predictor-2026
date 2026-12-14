// Código do Worker cold-sbrasileirao-predictor-apiilence-07ef
// Base: versão lida do painel da Cloudflare em 2026-12-04 (versão ativa c70eb815).
// Correção preparada para revisão (Profeta 2027): o padrão de temporada passa a ser
// a temporada do contrato aprovado (2027, explícita), em vez do padrão fixo 2026.
// Temporada nunca é inferida pelo ano/calendário; season=2026 explícito continua igual.
// Nenhum token ou chave com valor embutido: o token é o segredo de ambiente env.FOOTBALL_DATA_TOKEN.
// Este arquivo NÃO foi publicado/deployado; a versão ativa continua a do painel.
export default {
  async fetch(request, env) {
    const cors = {
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Methods": "GET, OPTIONS",
      "Access-Control-Allow-Headers": "Content-Type",
      "Content-Type": "application/json; charset=utf-8"
    };

    const responder = (dados, status = 200) =>
      new Response(JSON.stringify(dados), {
        status,
        headers: cors
      });

    // CORS
    if (request.method === "OPTIONS") {
      return new Response(null, {
        status: 204,
        headers: cors
      });
    }

    if (request.method !== "GET") {
      return responder({
        error: "Método não permitido"
      }, 405);
    }

    // Verifica configuração
    if (!env.FOOTBALL_DATA_TOKEN) {
      return responder({
        error: "Token FOOTBALL_DATA_TOKEN não configurado"
      }, 500);
    }

    const url = new URL(request.url);
    const endpoint = url.searchParams.get("endpoint") || "status";

    const API_BASE =
      "https://api.football-data.org/v4";

    const COMPETITION = "BSA";

    // Contrato de temporada aprovado (Profeta 2027): temporada explícita,
    // nunca inferida pelo ano. Usada só quando o parâmetro season não vem.
    const COMPETITION_ID = "brasileirao-serie-a";
    const TEMPORADA_PADRAO = 2027;
    const EDITION_ID_PADRAO = `${COMPETITION_ID}-${TEMPORADA_PADRAO}`;

    // Temporadas históricas solicitadas
    const TEMPORADAS_HISTORICAS = [
      2022,
      2023,
      2024,
      2025
    ];

    // Validação da temporada
    function obterTemporada(valor, padrao = TEMPORADA_PADRAO) {
      const temporada = Number(valor || padrao);

      if (
        !Number.isInteger(temporada) ||
        temporada < 2000 ||
        temporada > 2100
      ) {
        throw new Error("Temporada inválida");
      }

      return temporada;
    }

    // Consulta à Football-Data.org
    async function consultarAPI(caminho) {
      const response = await fetch(
        `${API_BASE}${caminho}`,
        {
          method: "GET",
          headers: {
            "X-Auth-Token": env.FOOTBALL_DATA_TOKEN
          }
        }
      );

      const texto = await response.text();

      let data;

      try {
        data = texto ? JSON.parse(texto) : {};
      } catch {
        throw new Error(
          `Resposta inválida da API: HTTP ${response.status}`
        );
      }

      if (!response.ok) {
        const erro = new Error(
          data.message ||
          `Erro na API: HTTP ${response.status}`
        );

        erro.status = response.status;
        erro.details = data;

        throw erro;
      }

      return data;
    }

    // Padroniza os jogos
    function formatarJogos(data, temporada) {
      return (data.matches || []).map((match) => ({
        id: match.id,
        temporada: temporada,
        rodada: match.matchday,
        data: match.utcDate,
        situacao: match.status,
        minuto: match.minute ?? null,
        acrescimos: match.injuryTime ?? null,

        mandante: {
          nome: match.homeTeam?.name || null,
          escudo: match.homeTeam?.crest || null
        },

        visitante: {
          nome: match.awayTeam?.name || null,
          escudo: match.awayTeam?.crest || null
        },

        placar: {
          mandante: match.score?.fullTime?.home ?? null,
          visitante: match.score?.fullTime?.away ?? null
        },

        vencedor: match.score?.winner || null
      }));
    }

    try {
      // STATUS
      if (endpoint === "status") {
        return responder({
          status: "online",
          service: "Brasileirão Predictor API",
          fornecedor: "Football-Data.org",
          competicao: COMPETITION,
          competitionId: COMPETITION_ID,
          temporadaPadrao: TEMPORADA_PADRAO,
          editionIdPadrao: EDITION_ID_PADRAO,
          tokenConfigurado: true
        });
      }

      // DADOS DA COMPETIÇÃO
      if (endpoint === "fd-competition") {
        const data = await consultarAPI(
          `/competitions/${COMPETITION}`
        );

        return responder(data);
      }

      // JOGOS DE UMA TEMPORADA
      if (endpoint === "fd-matches") {
        const temporada = obterTemporada(
          url.searchParams.get("season")
        );

        const data = await consultarAPI(
          `/competitions/${COMPETITION}/matches?season=${temporada}`
        );

        const jogos = formatarJogos(data, temporada);

        return responder({
          campeonato: "Brasileirão Série A",
          temporada,
          totalJogos: jogos.length,
          jogos
        });
      }

      // HISTÓRICO DE 2022 A 2025
      if (endpoint === "fd-history") {
        const jogosHistoricos = [];
        const temporadasConsultadas = [];
        const avisos = [];

        // Consultas sequenciais para reduzir
        // o risco de atingir o limite da API.
        for (const temporada of TEMPORADAS_HISTORICAS) {
          try {
            const data = await consultarAPI(
              `/competitions/${COMPETITION}/matches?season=${temporada}`
            );

            const jogos =
              formatarJogos(
                data,
                temporada
              );
            jogosHistoricos.push(...jogos);

            temporadasConsultadas.push({
              temporada,
              totalJogos: jogos.length,
              sucesso: true
            });

          } catch (error) {
            avisos.push({
              temporada,
              erro: error.message,
              status: error.status || 500
            });

            temporadasConsultadas.push({
              temporada,
              totalJogos: 0,
              sucesso: false
            });
          }
        }

        // Ordena cronologicamente
        jogosHistoricos.sort((a, b) =>
          new Date(a.data) - new Date(b.data)
        );

        return responder({
          campeonato: "Brasileirão Série A",
          temporadas: TEMPORADAS_HISTORICAS,
          totalTemporadas: temporadasConsultadas.length,
          totalJogos: jogosHistoricos.length,
          temporadasConsultadas,
          avisos,
          jogos: jogosHistoricos
        });
      }

      // CLASSIFICAÇÃO DE UMA TEMPORADA
      if (endpoint === "fd-standings") {
        const temporada = obterTemporada(
          url.searchParams.get("season")
        );

        const data = await consultarAPI(
          `/competitions/${COMPETITION}/standings?season=${temporada}`
        );

        const tabela = data.standings?.find(
          item => item.type === "TOTAL"
        )?.table || [];

        const clubes = tabela.map((time) => ({
          posicao: time.position,
          nome: time.team?.name || null,
          escudo: time.team?.crest || null,
          jogos: time.playedGames,
          vitorias: time.won,
          empates: time.draw,
          derrotas: time.lost,
          golsPro: time.goalsFor,
          golsContra: time.goalsAgainst,
          saldo: time.goalDifference,
          pontos: time.points,
          forma: time.form || null
        }));

        return responder({
          campeonato: "Brasileirão Série A",
          temporada,
          totalClubes: clubes.length,
          classificacao: clubes
        });
      }

      // ENDPOINT DESCONHECIDO
      return responder({
        error: "Endpoint inválido",
        endpoint
      }, 400);

    } catch (error) {
      return responder({
        error: "Falha na consulta",
        details: error.message,
        status: error.status || 500
      }, error.status || 500);
    }
  }
};
