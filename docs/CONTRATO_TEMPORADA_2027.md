# Contrato único de temporada — Brasileirão, o Profeta 2027

Data: 2026-12-04. Repositório: `jrnischjr-max/brasileirao-predictor-2026`, branch `develop/2027`.
Status: **implementado no app e no script de ranking (PR #16, branch `contrato-temporada-2027`)** — ver "Implementação" abaixo. O código do Worker NÃO foi alterado (não está neste repo); o padrão de temporada dele continua fixo em 2026 e a mudança dele é um passo posterior, via painel da Cloudflare.

Atualizado em 2026-12-04 com as decisões do usuário: ponto 1 — a hierarquia `seasons/2027/` é a canônica no Firestore (§4.3); ponto 2 — fonte alternativa gratuita para a temporada 2022 encontrada e viável (§6.2), aguardando aprovação da importação.

## Implementação (PR #16, 2026-12-05)

Implementado na branch `contrato-temporada-2027` → `develop/2027`:

- `EditionConfig` (app): única fonte de verdade — `competitionId`, `season = 2027`, `editionId`, `displayName`. Nenhum outro ponto do código contém 2026/2027 como temporada.
- `DadosBrasileirao`: toda chamada ao Worker envia `&season={season}`; cache particionado `cache_{endpoint}_{competitionId}_{season}.json`; HTTP 404 vira estado vazio ("temporada ainda sem jogos"), nunca erro nem queda para 2026.
- `TelaPalpites`: filtro por temporada explícita (sem inferir do ano da data); estado vazio de 2027 na aba.
- `MainActivity` (Jogos) e `TelaTabela`: temporada explícita + estado vazio de 2027.
- Ranking: app lê `seasons/2027/leaderboard/{editionId}`; script `atualizar_ranking.py` recebe `--season`/env `SEASON` (padrão 2027) e publica no mesmo caminho.
- Palpites do usuário: registros novos carregam `temporada`, `competitionId` e `editionId` explícitos.

Decisões onde o contrato não era explícito:

- **Documento do leaderboard:** o contrato escreve `seasons/2027/leaderboard`, mas esse caminho (3 segmentos) é uma coleção, não um documento. O documento é `seasons/2027/leaderboard/{editionId}` (coleção `leaderboard`, doc `brasileirao-serie-a-2027`) — mesmo padrão de `processing/{editionId}`.
- **Padrão do script de ranking:** o contrato (§5.2) dizia manter o padrão 2026 até a ativação explícita. Nesta branch o padrão é 2027: a cópia do script na `main` continua com o padrão antigo e segue publicando `rankings/2026` até que esta branch seja levada à `main`.
- **Worker:** sem mudança neste PR. O padrão sem parâmetro continua fixo em 2026 (`obterTemporada(valor, padrao = 2026)`); como app e script sempre enviam `season`, o padrão nunca dispara para o tráfego do Profeta. A mudança recomendada (exigir `season`, 400 quando ausente) fica para um passo posterior, via painel da Cloudflare.

Fica para depois (fora deste PR): importar os jogos de 2027 em `seasons/2027/matches` (depende da tabela da CBF), bootstrap preseason, decisão do plano Pro da API-Football, generalização do parser Transfermarkt, modelo de empate com sinal por jogo.

Base: `docs/ARQUITETURA_2027.md`, `docs/DIAGNOSTICO_INICIAL_2027.md`, `docs/ARQUITETURA_MOTOR_INCREMENTAL_2027.md` e `docs/CONFIGURAR_RANKING.md` (branch `develop/2027`), confrontados com as auditorias em `auditoria-develop-2027.md` e `auditoria-worker-firestore-2027.md`.

## Convenção de marcação

- **[FATO VERIFICADO]** — confirmado por leitura de código, documento da branch ou sonda ao vivo no Worker em 2026-12-04.
- **[DECISÃO PROPOSTA — aguardando aprovação]** — desenho novo deste contrato, ainda não aprovado pelo usuário. Nada aqui é obrigatório até a aprovação.
- **[A DEFINIR]** — não é possível decidir sem um insumo externo (código do Worker, regras do Firestore, decisão do usuário).

---

## 1. Definições exatas

### 1.1 Identificadores da edição

| Campo | Valor | Origem |
|---|---|---|
| `competitionId` | `"brasileirao-serie-a"` | **[FATO VERIFICADO]** proposto em `ARQUITETURA_2027.md`, `DIAGNOSTICO_INICIAL_2027.md` e `ARQUITETURA_MOTOR_INCREMENTAL_2027.md` |
| `season` | `2027` (inteiro) | **[FATO VERIFICADO]** idem |
| `editionId` | `"brasileirao-serie-a-2027"` | **[FATO VERIFICADO]** proposto em `DIAGNOSTICO_INICIAL_2027.md` e `ARQUITETURA_MOTOR_INCREMENTAL_2027.md` |
| Nome oficial da edição | **Brasileirão, o Profeta 2027** | **[FATO VERIFICADO]** `ARQUITETURA_2027.md` |
| Assinatura | **By Nisch** | **[FATO VERIFICADO]** `ARQUITETURA_2027.md` |
| `applicationId` | `br.com.jrnischjr.brasileiraopredictor` (mantido) | **[FATO VERIFICADO]** `ARQUITETURA_2027.md` manda manter até decisão explícita de publicação |

### 1.2 `matchId` estável

- **[FATO VERIFICADO]** Cada partida do Worker já carrega um campo `id` (verificado ao vivo em `fd-matches`: campos `id, temporada, rodada, data, situacao, minuto, acrescimos, mandante{nome, escudo}, visitante{nome, escudo}, placar{mandante, visitante}, vencedor`).
- **[DECISÃO PROPOSTA — aguardando aprovação]** O `matchId` do contrato é o `id` do upstream (football-data.org, via Worker), usado sem alteração. Ele é estável entre as temporadas porque nunca se repete entre partidas. Em documentos do Firestore, o `matchId` aparece sempre qualificado por edição, no formato `{competitionId}_{season}_{matchId}` (ver §4) — assim, mesmo que dois anos tivessem o mesmo `id` bruto, os documentos nunca colidem.
- **[DECISÃO PROPOSTA — aguardando aprovação]** Nenhuma partida pode ser identificada apenas por "mandante x visitante + data". Adiamentos mudam a data; o `matchId` não muda.

### 1.3 `round` (rodada)

- **[FATO VERIFICADO]** O Brasileirão Série A tem 38 rodadas e 380 jogos por temporada (verificado ao vivo: `fd-matches` 2026 = 380 jogos, 38 rodadas, datas 2026-01-28 a 2026-12-03).
- **[DECISÃO PROPOSTA — aguardando aprovação]** `round` é um inteiro de 1 a 38, sempre acompanhado de `competitionId` e `season`. Rodadas incompletas (jogos adiados) são tratadas como "rodada aberta" até todos os jogos terem resultado ou nova data — nenhuma previsão é congelada por rodada, e sim por partida (ver §7 e §8).

### 1.4 Regra de ouro: temporada nunca é inferida pelo ano

- **[FATO VERIFICADO]** `ARQUITETURA_2027.md`: "A temporada deve ser uma dimensão explícita dos dados, nunca inferida apenas pelo ano atual."
- **[DECISÃO PROPOSTA — aguardando aprovação]** Consequências obrigatórias na implementação:
  - Nenhum código pode usar o ano corrente do relógio (`Calendar`, `LocalDate.now().year` ou equivalente) como temporada.
  - O fallback atual em `TelaPalpites.kt:129-137` — `optString("data").take(4)` quando o campo `temporada` falta — **deve ser removido**. Partida sem `temporada` explícita é dado inválido e deve ser registrada como tal, nunca "adivinhada" pelo ano da data.
  - A temporada ativa do app vem de **uma única fonte de verdade** (ver §3.1). Toda consulta — jogos, tabela, histórico, palpites, ranking — recebe `competitionId` + `season` explicitamente.

---

## 2. Worker Cloudflare

URL base **[FATO VERIFICADO]**: `https://cold-sbrasileirao-predictor-apiilence-07ef.jrnischjr.workers.dev/`

### 2.1 Endpoints e o parâmetro `season`

**[FATO VERIFICADO]** (sonda ao vivo, 2026-12-04). Os três endpoints são GET públicos, sem autenticação do lado do cliente; a chave da football-data.org fica no servidor (`"tokenConfigurado": true` na raiz).

| Endpoint | Comportamento verificado |
|---|---|
| `?endpoint=fd-matches` | 2026, 380 jogos, todos FINISHED |
| `?endpoint=fd-matches&season=2025` | 200 — devolve 2025, 380 jogos |
| `?endpoint=fd-matches&season=2023` | 200 — devolve 2023, 380 jogos |
| `?endpoint=fd-matches&season=2027` | **404** `{"error":"Falha na consulta","details":"The resource you are looking for does not exist.","status":404}` — a temporada ainda não existe no upstream |
| `?endpoint=fd-matches&season=abc` | **500** `{"error":"Falha na consulta","details":"Temporada inválida"}` — erro do upstream vaza sem validação amigável |
| `?endpoint=fd-matches&temporada=2025` | 200, mas **devolve 2026** — o parâmetro `temporada=` é **ignorado**; o nome certo é `season` |
| `?endpoint=fd-standings` | 2026, 20 clubes |
| `?endpoint=fd-standings&season=2025` | 200 — devolve 2025 |
| `?endpoint=fd-history` | `temporadas: [2022,2023,2024,2025]`, `totalJogos: 1140` (2023–2025 com 380 cada; 2022 com 0 — ver §6) |
| `?endpoint=fd-history&season=2025` | 200 — estreita para só os 380 jogos de 2025 |
| `?endpoint=fd-lineups` / `fd-injuries` | **400** `{"error":"Endpoint inválido"}` — não existem (ver §7) |
| Sem `endpoint` | 200 — status online do serviço |

### 2.2 Regras do contrato no Worker

- **[DECISÃO PROPOSTA — aguardando aprovação]** Todo endpoint que serve dados de temporada **exige** o parâmetro `season` (inteiro). O cliente 2027 sempre o envia; nenhuma chamada 2027 pode omiti-lo.
- **[FATO VERIFICADO — código do Worker lido em 2026-12-04]** Comportamento sem parâmetro: o padrão é **fixo em 2026**, não dinâmico — `obterTemporada(valor, padrao = 2026)`. Ou seja, sem `season` o Worker sempre devolve 2026, e em 2027 o app continuaria mostrando 2026 se não passar o parâmetro. O código foi lido do painel da Cloudflare em 2026-12-04 (versão ativa c70eb815) e guardado em `workspace/brasileirao-profeta-2027/worker.js` (289 linhas, sem token embutido — só a referência a `env.FOOTBALL_DATA_TOKEN`).
- **[DECISÃO PROPOSTA — aguardando aprovação]** Quando o código for visto, o padrão sem parâmetro deve ser definido explicitamente como uma destas duas opções (a escolher): (a) temporada corrente do calendário oficial, ou (b) erro 400 exigindo `season`. A opção (b) é a recomendada, porque um padrão silencioso é o que hoje faz o app mostrar 2026 sem ninguém pedir.
- **[FATO VERIFICADO]** Temporada inexistente no upstream devolve 404. **[DECISÃO PROPOSTA — aguardando aprovação]** O cliente deve tratar 404 como "temporada ainda sem jogos publicados" (estado vazio legítimo, não erro fatal) e exibir isso ao usuário — nunca cair para outra temporada nem mostrar dados de 2026 no lugar.
- **[FATO VERIFICADO]** `season` inválido hoje vaza 500 do upstream. **[DECISÃO PROPOSTA — aguardando aprovação]** O Worker deve validar `season` antes de chamar o upstream (inteiro entre 2022 e o ano corrente + 1) e devolver 400 com mensagem clara quando inválido.
- **[FATO VERIFICADO]** As respostas do Worker não trazem `Cache-Control`; o upstream limita a 10 req/min no plano gratuito e o limite foi atingido durante a sonda (429). **[DECISÃO PROPOSTA — aguardando aprovação]** O Worker passa a responder com `Cache-Control` para dados encerrados (jogos finalizados e histórico: cache longo, ex. 1 dia) e curto para dados vivos (tabela e jogos do dia). O app não pode depender de chamar `fd-history` ao vivo: a base histórica é importada uma vez no servidor (ver §6).

### 2.3 O que muda para 2027 no Worker

- **[DECISÃO PROPOSTA — aguardando aprovação]** Nenhum endpoint novo de dados de jogos é necessário para 2027: os três existentes já aceitam `season`. O que muda é o cliente passar o parâmetro sempre — e o servidor, quando os jogos de 2027 forem publicados na football-data.org, passar a responder `season=2027` com 200 em vez de 404. Hoje não há como testar 2027 de ponta a ponta.
- **[DECISÃO PROPOSTA — aguardando aprovação]** Endpoints de previsões prontas e snapshots **não existem hoje** (o Worker só serve jogos, tabela e histórico brutos). Se e quando forem criados, seguem o mesmo contrato: `season` explícito, `editionId` na resposta, e nunca misturar temporadas. Não são inventados neste contrato — sua criação pertence ao item de snapshots (prioridade 4 da auditoria).

---

## 3. Cliente Android

**[FATO VERIFICADO]** Hoje não existe contrato de temporada em código: zero ocorrências de `2027`, `season`, `competitionId` ou `editionId` em qualquer `.kt` da `develop/2027`; filtro `temporada == 2026` hardcoded em `TelaPalpites.kt:129-137`; variável `base2026` em `TelaPalpites.kt:241`; caches com nomes fixos em `DadosBrasileirao.kt:18-20`.

### 3.1 Única fonte de verdade no app

**[DECISÃO PROPOSTA — aguardando aprovação]** Criar uma única fonte de verdade da edição ativa — por exemplo, um objeto `EditionConfig` — com exatamente estes campos:

- `competitionId = "brasileirao-serie-a"`
- `season = 2027`
- `editionId = "brasileirao-serie-a-2027"`
- `displayName = "Brasileirão, o Profeta 2027"`

Toda tela, serviço e cache lê dessa fonte. Nenhum outro ponto do código pode conter o literal `2026` ou `2027` como temporada. A edição 2026 continua existindo como configuração separada (laboratório), e a troca entre elas é uma mudança de configuração — nunca uma busca-e-substituição no código.

### 3.2 Onde o contrato entra, arquivo por arquivo

| Arquivo | Hoje **[FATO VERIFICADO]** | Contrato **[DECISÃO PROPOSTA]** |
|---|---|---|
| `DadosBrasileirao.kt` | `BASE_URL` fixa; métodos `buscarJogos`, `buscarClassificacao`, `buscarHistorico` sem parâmetro de temporada; chama `?endpoint=fd-matches` etc. sem `season` | Todos os métodos públicos recebem `competitionId` + `season` (ou o `EditionConfig`) e montam a URL com `&season={season}`. Nenhuma chamada sem `season`. |
| `TelaPalpites.kt` | Filtro `temporada == 2026` + fallback pelo ano da data; base `base2026` | O filtro recebe a temporada da fonte de verdade; o fallback pelo ano da data é removido (§1.4). O motor recebe exclusivamente partidas da temporada ativa + o histórico pré-calculado (ver §6). |
| `MotorPalpites.kt` | Reconstrói o Elo do zero a cada partida (`1500.0` inicial, `k = 20.0`, mandante `65.0`), percorrendo todo o histórico | O motor passa a ler o estado pré-calculado (snapshot) em vez de reconstruir o histórico a cada rodada. A mudança do motor em si pertence ao item de snapshots (prioridade 4); este contrato só fixa que o motor recebe `editionId` + `cutoff` (ponto de corte temporal) como entrada, e nunca infere a temporada. |
| `TelaTabela.kt` | Título hardcoded `"🏆 CLASSIFICAÇÃO BRASILEIRÃO 2026"` (linha 68) | Título montado a partir do `displayName` da edição ativa. Nenhum ano hardcoded em texto de interface. |
| `MainActivity.kt` | Textos `"PREDICTOR 2026"`, `"RANKING DOS TORCEDORES 2026"`, `"JOGOS DO BRASILEIRÃO 2026"`; lê `rankings/2026` fixo (linha 810); lista fixa dos 20 clubes da Série A 2026 (linhas 1624-1646) | Textos montados a partir da edição ativa; ranking lido de `seasons/{season}/leaderboard` (§4.3); lista de clubes vinda da temporada ativa (a lista da Série A 2027 ainda precisa ser definida quando os clubes forem conhecidos — fora do escopo deste contrato). |
| `HistoricoPalpitesNuvem.kt` | Caminho `users/{uid}/historicoPalpites/{idJogo}`; campo `temporada` só copiado do JSON | Leitura de 2026 mantida por compatibilidade (ver §4.3); escrita 2027 segue o particionamento do §4. |
| `AtualizadorApp.kt` | Consulta Releases do repo `brasileirao-predictor-2026` | Sem mudança nesta etapa. A decisão sobre repo/nome de publicação 2027 é posterior e não faz parte deste contrato. |
| `app/build.gradle.kts` | `versionName = "2.0.$buildNumber"`, `versionCode = 10000 + buildNumber` | Sem mudança de versionamento neste contrato. O `applicationId` é mantido até decisão explícita de publicação (`ARQUITETURA_2027.md`). |

### 3.3 Cache local particionado por temporada

**[FATO VERIFICADO]** Hoje: `cache_jogos_2026.json`, `cache_classificacao_2026.json`, `cache_historico_2025.json` — nomes fixos, sem partição.

**[DECISÃO PROPOSTA — aguardando aprovação]** Novo padrão de nome, sempre com competição e temporada:

- `cache_jogos_{competitionId}_{season}.json` — ex.: `cache_jogos_brasileirao-serie-a_2027.json`
- `cache_classificacao_{competitionId}_{season}.json`
- `cache_historico_{competitionId}_{season}.json` (um arquivo por temporada histórica importada)

Regras:

- O cache de uma temporada nunca é lido como se fosse de outra. Se o arquivo da temporada ativa não existe, o app busca do Worker — nunca reutiliza o arquivo de 2026.
- Os arquivos antigos (`cache_jogos_2026.json` etc.) **não são apagados nem renomeados** nesta etapa: continuam servindo a edição-laboratório 2026 até que a migração seja testada. A convivência dos dois conjuntos de arquivos é o teste de isolamento (§8).
- O histórico pré-calculado 2022–2026 (ver §6) é servido do servidor; o cache local guarda apenas a cópia da temporada ativa e do histórico que o app já baixou, sempre identificado por `season`.

### 3.4 Textos sem ano hardcoded

**[DECISÃO PROPOSTA — aguardando aprovação]** Nenhum literal de ano em texto de interface, título de tela, nome de cache ou nome de documento. O ano exibido vem sempre de `season`/`displayName` da edição ativa. A lista completa de ocorrências a corrigir está em `auditoria-develop-2027.md` §7 (`MainActivity.kt:483, 1029, 1173, 1286`; `TelaTabela.kt:68`; `TelaPalpites.kt:129, 137, 241, 255`; `DadosBrasileirao.kt:18-19`; `AndroidManifest.xml` — label `"Brasileirão Predictor 2026"`).

---

## 4. Firestore

Projeto **[FATO VERIFICADO]**: `brasileirao-predictor-2026` (`app/google-services.json`).

### 4.1 O que já existe e fica como está

**[FATO VERIFICADO]** (verificado no código e nos scripts):

| Caminho | Conteúdo |
|---|---|
| `users/{uid}` | Perfil: `name`, `email`, `favoriteTeam` |
| `users/{uid}/historicoPalpites/{idJogo}` | Palpite por jogo, doc id = id do jogo. Campos incluem `temporada` (só copiada do JSON — **não particiona nada**), `origem` (`SIMULACAO_HISTORICA` ou palpite real), probabilidades, placares e acertos |
| `rankings/{season}` — hoje só o documento `2026` | Documento único: `season, updatedAt, matchesProcessed, participants, top10[], movementReferenceRound, roundHistory` |

### 4.2 O que fica global e o que é particionado

**[DECISÃO PROPOSTA — aguardando aprovação]**, seguindo `ARQUITETURA_2027.md` ("autenticação e dados básicos de perfil podem permanecer globais; os dados competitivos devem ser particionados por temporada"):

| Dado | Escopo | Justificativa |
|---|---|---|
| Autenticação (Firebase Auth) e `users/{uid}` (perfil: nome, e-mail, time do coração) | **Global** | A pessoa é a mesma nas duas edições; o time do coração não muda com a temporada |
| Partidas, tabela, palpites do motor, resultados, classificação, ranking, pontuação, estado pré-calculado, contexto pré-jogo | **Particionado por edição** | São dados competitivos; misturá-los corrompe ranking e histórico |

### 4.3 Caminhos exatos para 2027 — hierarquia `seasons/{season}/` (canônica)

**[DECISÃO APROVADA PELO USUÁRIO — 2026-12-04]** A hierarquia `seasons/{season}/`, proposta em `ARQUITETURA_2027.md`, é a estrutura física canônica no Firestore. Não existe segunda estrutura: as coleções detalhadas de `ARQUITETURA_MOTOR_INCREMENTAL_2027.md` §5 são mapeadas para dentro dessa hierarquia, como subcoleções e documentos de cada temporada. A divergência de nomenclatura entre os dois documentos está resolvida — este é o mapa único.

| Caminho canônico | Corresponde a (doc de motor incremental §5) | Conteúdo |
|---|---|---|
| `seasons/2027/matches/{competitionId}_{season}_{matchId}` | `historico_partidas` | Jogos históricos e metadados da fonte (competição, temporada, rodada, data/hora, mandante e visitante com IDs estáveis, estádio/local, status, placar final, estatísticas, fonte/proveniência, horário de coleta, versão do importador) |
| `seasons/2027/team-states/{editionId}_{teamId}_{cutoff}` | `estado_equipes` | Estado estatístico por clube e corte temporal (Elo, força ofensiva/defensiva, mandante/visitante, forma últimos 5 e 10 jogos, descanso, confrontos diretos, tamanho da amostra, confiança) |
| `seasons/2027/round-stats/{editionId}_{round}` | `estatisticas_rodada` | Snapshot consolidado da rodada |
| `seasons/2027/context/{editionId}_{matchId}` | `contexto_partidas` | Ausências, escalações e demais fatos atuais (ver §7) |
| `seasons/2027/predictions/{editionId}_{matchId}/versions/{predictionVersion}` | `previsoes/.../versoes` | Versões imutáveis da previsão (ver §7) |
| `seasons/2027/predictions/{editionId}_{matchId}/official/current` | `previsoes/.../oficial` | Referência ao snapshot congelado e estado atual da previsão (o ponteiro vive em `official/current`: `.../official`, com 5 segmentos, não é um documento Firestore válido) |
| `seasons/2027/leaderboard` | `rankings/2027` (e `leaderboard` de `ARQUITETURA_2027.md`) | Ranking da edição 2027, mesmo formato do documento `rankings/2026` (ver §5) |
| `seasons/2027/processing/{editionId}` | `controle_processamento` | Cursor, última rodada consolidada, versões de dados e do modelo |

Regras da hierarquia:

- Todo documento competitivo vive sob `seasons/{season}/` e carrega os campos `competitionId`, `season` e `editionId` **[FATO VERIFICADO — exigência do doc de motor incremental §5]**.
- O documento de uma partida é identificado por `{competitionId}_{season}_{matchId}`; o mesmo padrão vale para estados, contextos e previsões, sempre qualificado por `editionId`.
- O ranking 2027 é o documento `seasons/2027/leaderboard` — o caminho `rankings/2027` (topo) **não** é criado; o documento `rankings/2026` continua existindo como está, para a edição-laboratório 2026.
- Nenhuma coleção de topo nova é criada para 2027 fora de `seasons/2027/` (exceção: `users/{uid}`, global, ver §4.2).

### 4.4 Migração que preserva 2026

**[FATO VERIFICADO]** `ARQUITETURA_2027.md` e `DIAGNOSTICO_INICIAL_2027.md`: preservar os registros de 2026; não apagar nem sobrescrever palpites, ranking ou histórico ao preparar 2027; nenhum dado antigo deve ser movido ou apagado sem migração testada.

**[DECISÃO PROPOSTA — aguardando aprovação]** Regras de migração:

1. **Nada é movido.** Os documentos 2026 permanecem exatamente onde estão (`users/{uid}/historicoPalpites`, `rankings/2026`). A edição 2027 é construída em caminhos novos (§4.3). Não há migração de dados antigos — há apenas convivência.
2. **Leitura 2026 por compatibilidade.** O app 2027 continua lendo `historicoPalpites` 2026 para exibir o histórico do usuário, filtrando pelo campo `temporada == 2026`. A escrita de palpites novos usa os caminhos 2027.
3. **O palpite do usuário é registro separado do palpite do motor.** O palpite do motor é automático e versionado (§7); o palpite do usuário continua opcional e independente, e sua pontuação não se mistura com a base histórica compartilhada.
4. **Idempotência.** Reimportar uma temporada não duplica partidas: o documento é identificado por `{competitionId}_{season}_{matchId}` e a reimportação atualiza, nunca duplica. Resultado corrigido pela fonte gera atualização auditável, não uma segunda partida.
5. **Sem exclusão.** Nenhum documento 2026 é apagado em nenhuma etapa — nem na publicação.

### 4.5 Regras do Firestore — lacuna conhecida

**[FATO VERIFICADO]** Não existe `firestore.rules` nem `firebase.json` no repositório; as regras vivem só no Firebase Console e não puderam ser verificadas. O único trecho de regra por escrito está em `docs/CONFIGURAR_RANKING.md` §2, como instrução para adicionar (não confirmado se foi aplicado):

```text
match /rankings/{season} {
  allow read: if request.auth != null;
  allow write: if false;
}
```

**[DECISÃO PROPOSTA — aguardando aprovação]** Princípios das regras 2027 (a escrever somente após exportar as regras atuais — ver §8.3):

- Previsões oficiais, partidas, estados e snapshots: leitura para usuário autenticado; **escrita só pelo servidor** (conta de serviço). O app nunca escreve previsão oficial.
- `users/{uid}` e palpites do usuário: somente o dono lê/escreve os próprios documentos (a confirmar contra as regras atuais).
- `seasons/{season}/leaderboard`: leitura autenticada, escrita bloqueada para o app — o padrão já documentado em `CONFIGURAR_RANKING.md` se estende naturalmente a `seasons/2027/leaderboard`, sem mudança de forma.
- Nenhuma coleção 2027 recebe regra antes de as regras atuais serem exportadas e revisadas.

---

## 5. Ranking

### 5.1 Hoje **[FATO VERIFICADO]**

- `scripts/atualizar_ranking.py:23` tem `SEASON = 2026` fixo; escreve `rankings/2026` (linha 75); lê `fd-matches`, filtra `temporada == 2026`, varre todos os `users` e pontua o `historicoPalpites` de cada um.
- Workflow `.github/workflows/ranking-diario.yml`: diário, 09:00 UTC (06:00 em Brasília); dispara também por push na `main` quando o script muda.
- Credencial: conta de serviço Firebase no secret `FIREBASE_SERVICE_ACCOUNT_JSON`, função `roles/datastore.user` (ver `CONFIGURAR_RANKING.md` §1 — nunca enviar esse JSON por chat nem colocá-lo no repositório).
- O app lê o documento fixo `rankings/2026` (`MainActivity.kt:810`) e não escreve em `rankings`.

### 5.2 Contrato 2027 **[DECISÃO PROPOSTA — aguardando aprovação]**

- O script recebe a temporada como parâmetro (variável de ambiente ou argumento, ex. `SEASON=2027`), em vez de constante fixa. O padrão continua `2026` até a ativação explícita da edição 2027 — a troca do padrão é um ato separado, com aprovação.
- O documento de saída passa a ser `seasons/{season}/leaderboard` — `seasons/2027/leaderboard` para a nova edição (§4.3). O documento `rankings/2026` não é tocado, e o workflow 2026 continua rodando até a ativação.
- O script lê os palpites do usuário da edição correspondente (ver §4.4) e filtra `season == {season}` em todas as consultas — nunca mistura palpites de duas temporadas na mesma pontuação.
- O formato do documento é o mesmo de 2026 (`season, updatedAt, matchesProcessed, participants, top10[], movementReferenceRound, roundHistory`), com `season` preenchido com a temporada do ranking.
- O app lê `seasons/{season}/leaderboard` a partir da edição ativa (§3.1), e continua sem escrever em `rankings` nem em `seasons/{season}/leaderboard`.

---

## 6. Histórico 2022–2026: o que é importável e o buraco de 2022

### 6.1 Cobertura verificada **[FATO VERIFICADO]** (sonda ao vivo, 2026-12-04)

| Temporada | Fonte | Status |
|---|---|---|
| 2022 | `fd-history` (tenta 2022) | **0 jogos, `sucesso: false`** — upstream 403: *"The resource you are looking for is restricted and apparently not within your permissions. Please check your subscription."* |
| 2023 | `fd-history` | 380 jogos, completo |
| 2024 | `fd-history` | 380 jogos, completo |
| 2025 | `fd-history` (e `fd-matches&season=2025`) | 380 jogos, completo |
| 2026 | `fd-matches` | 380 jogos, completo, todos FINISHED (2026-01-28 a 2026-12-03) |

Total importável hoje pelo Worker: **1.520 jogos (2023–2026)**. O plano "2022–2026" (1.900 jogos) nasce incompleto por falta de 2022.

### 6.2 Decisão — 2022: fonte alternativa encontrada e viável

**Pesquisa feita em 2026-12-04** (relatório completo em `fonte-2022-alternativa.md`). O usuário pediu para tentar conseguir 2022 em outra fonte e, se não desse, deixar a base a partir de 2023. **Deu: há fonte gratuita e viável para 2022.** Veredito: a base histórica pode ser 2022–2026 (1.900 jogos), sem upgrade de plano e sem custo.

**Fonte recomendada — API-Football (plano gratuito):**
- A documentação oficial da API-Football (2026) afirma: o plano gratuito cobre as temporadas de `Ano-4` até `Ano-2`, ou seja, em 2026 cobre **2022, 2023 e 2024**. O endpoint `/fixtures?league=<id>&season=2022` devolve data e hora, estádio, status, mandante, visitante, placar final e rodada (`league.round`, ex. "Regular Season - 1") — todos os campos mínimos do §4.3.
- Acesso: conta gratuita, sem cartão; chave enviada no header `x-apisports-key`. Limite do plano gratuito: **100 requisições/dia, 10/min**. Uma temporada inteira (380 jogos) cabe em poucas requisições paginadas — folga total para uma importação única.
- **Atenção — a janela desliza:** em 2027 o plano gratuito passa a cobrir 2023–2025 e 2022 sai da janela. A importação de 2022 por essa fonte precisa acontecer **ainda em 2026**, e o dado fica guardado em `seasons/2022/matches` — depois de importado, a janela não importa mais.

**Fonte de reserva — openfootball (domínio público, CC0):**
- Repositório `openfootball/south-america`, pasta `brazil`: Série A de 2018 a 2026, 3.317 jogos confirmados, sem chave, sem conta, sem limite — dados em domínio público, uso livre inclusive comercial. Os arquivos no formato Football.TXT trazem data, mandante, visitante, placar e rodada (seções "Round N"). Serve como reserva duradoura, sem janela que expire, e como conferência cruzada da importação principal.

**Outras fontes avaliadas e descartadas:**
- Dataset BCAS (Kaggle + GitHub `czekster/BCAS`, arquivo `matches-2003-2024.txt`): público, gratuito, com os dados de 2022 enviados em 14/11/2022 e validados pelo autor contra a classificação oficial. Serve como segunda conferência, mas a rodada não foi confirmada no cabeçalho do arquivo — por isso fica como validação, não como fonte principal.
- Football-Charts (dataset aberto, CC BY 4.0): Série A só de 2023 a 2025 (1.135 jogos) — **não tem 2022**.
- API-Ninjas (plano gratuito): só a temporada atual — **não tem 2022**.
- Sportmonks e TheStatsAPI: pagos (a partir de US$ 50/mês) — descartados, sem necessidade.
- TheSportsDB: cobertura de 2022 no plano gratuito não confirmada — não é preciso, já há duas fontes viáveis.
- FBref e soccerstats.com: têm a tabela completa de 2022 na web (38 rodadas, 380 jogos, campeão Palmeiras com 81 pontos), mas sem API ou download — servem só como conferência cruzada.

**[DECISÃO PROPOSTA — aguardando aprovação]** Importar 2022 pela API-Football (plano gratuito, ainda em 2026), validar contra openfootball e BCAS e contra a tabela final (380 jogos, 38 rodadas, Palmeiras campeão com 81 pontos, 9 abr–13 nov 2022), e gravar em `seasons/2022/matches`. Com isso a base fica 2022–2026, 1.900 jogos. Se a importação falhar na validação, cai a regra de contingência: base a partir de 2023 (1.520 jogos) e 2022 fica como lacuna documentada.

### 6.3 Importador **[DECISÃO PROPOSTA — aguardando aprovação]**

- Importação idempotente, uma temporada por vez, com cursor e versão do importador registrados em `seasons/{season}/processing/{editionId}`.
- Normalização de nomes/IDs de clubes e partidas antes de gravar; reprodução cronológica sem usar informação futura.
- **Nenhuma temporada entra na base sem contagem e validação por temporada** (380 jogos, 38 rodadas, sem duplicatas, sem placar ausente em jogo finalizado). Uma temporada incompleta nunca é apresentada como completa, e o motor registra de quais temporadas sua base foi construída. Para 2022, a validação usa a tabela final oficial como referência (ver §6.2).
- A carga inicial gera os snapshots por rodada/data (ver §4.3, `seasons/2027/team-states` e `seasons/2027/round-stats`); depois, cada rodada encerrada só atualiza o snapshot seguinte — o app nunca recalcula a base inteira.
- Correção histórica da fonte: reprocessar a partir do primeiro evento afetado, nunca recalcular tudo em toda consulta.

---

## 7. Camada de contexto pré-jogo (desfalques e convocações)

### 7.1 Lugar reservado no contrato — sem provedor inventado

**[FATO VERIFICADO]** Hoje não existe nenhuma entrada de desfalque no cálculo: zero ocorrências de desfalque, convocado, lesionado, suspenso, escalação, titular ou seleção em todos os `.kt` e `.py` da branch. O "contextual" atual é só forma recente, força do adversário e confronto direto. Não há endpoint de desfalques/escalações no Worker (`fd-lineups` e `fd-injuries` devolvem 400). Nenhum provedor de cenário atual foi identificado ou validado.

**[DECISÃO PROPOSTA — aguardando aprovação]** O lugar da camada no contrato é `seasons/{season}/context/{editionId}_{matchId}` (a coleção `contexto_partidas` do doc de motor incremental §2.3, mapeada para dentro da hierarquia — ver §4.3), com os seguintes campos por observação:

- `clube` e `jogador` (com IDs estáveis quando houver)
- `tipo`: lesão, dúvida, retorno, suspensão, convocação, escalação provável, escalação oficial, treinador, carga/descanso
- `status`: confirmado, provável, duvidoso, descartado
- `fonte`, `url` ou identificador da fonte, `coletadoEm`, `atualizadoEm`, `confianca`
- Conflitos entre fontes ficam explícitos, resolvidos por prioridade e confiança

Regras vindas do doc de motor incremental (§2.3 e §6), adotadas neste contrato:

- **Ausência de notícia nunca é tratada como disponibilidade confirmada.** Sem informação, o campo é "desconhecido" — e o app exibe isso claramente.
- Ajustes de elenco são calibrados por importância/posição do jogador e qualidade do substituto, **nunca por simples contagem de ausentes** (5 desfalques de reservas não pesam o mesmo que 5 titulares).
- Sem dupla contagem entre lesão, convocação e escalação.
- Se a informação for incerta, o peso do ajuste cai junto com a confiança.

### 7.2 Ciclo de vida da previsão **[FATO VERIFICADO — especificado no doc de motor incremental §4, não implementado]**

Cada partida tem versões preservadas, com timestamp, probabilidades 1X2, placar estimado, versão do motor, versão dos dados e fatores que alteraram a previsão:

- `PREVIEW_INITIAL` — primeira previsão estatística, baseada no histórico disponível
- `CONTEXT_UPDATED` — revisões após novas informações de elenco/cenário
- `LINEUP_CONFIRMED` — revisão após escalações oficiais, quando disponíveis
- `LOCKED_AT_KICKOFF` — snapshot oficial congelado no início real da partida

A versão congelada no início real é a referência oficial para avaliar acertos. Nenhuma informação publicada após o início pode alterá-la retroativamente. Se o jogo for adiado antes do início, a previsão permanece revisável até o novo início real. Se a fonte corrigir o resultado depois, atualiza-se o resultado da partida sem modificar o palpite congelado.

Exemplo de aplicação (o caso do usuário): Flamengo x Mirassol no Maracanã, Flamengo sem 5 titulares convocados — a previsão nasceria `PREVIEW_INITIAL` com probabilidade alta para o Flamengo e, ao chegar a informação das convocações, geraria uma versão `CONTEXT_UPDATED` com a probabilidade ajustada para baixo e o motivo registrado. Hoje esse ajuste não existe; com a camada, ele passa a existir — desde que haja fonte.

### 7.3 O que falta para a camada existir **[A DEFINIR — decisão do usuário]**

- Um provedor de cenário atual (lesões, suspensões, convocações, escalações) com cobertura temporal confiável. Nenhum provedor pago deve ser contratado sem decisão explícita (regra do doc de motor incremental).
- Sem fonte validada, a camada fica reservada no contrato e o app exibe "dados de elenco não disponíveis" — nunca inventa desfalques nem assume elenco completo.

---

## 8. Regras de validação e testes de isolamento 2026/2027

### 8.1 Testes obrigatórios antes de qualquer ativação **[DECISÃO PROPOSTA — aguardando aprovação]**

1. **Isolamento de leitura:** com a edição 2027 ativa, nenhuma consulta retorna partida, palpite, ranking ou cache de 2026 — e vice-versa.
2. **Isolamento de escrita:** um palpite feito na edição 2027 não aparece no histórico 2026; o ranking 2026 não muda quando o ranking 2027 é gerado.
3. **Preservação 2026:** após todas as mudanças, `rankings/2026`, `users/{uid}/historicoPalpites` e os caches 2026 estão byte a byte iguais ao antes (comparação antes/depois).
4. **Cache:** o app com cache de 2026 no disco, ao trocar para a edição 2027, não exibe dados de 2026; ao voltar para 2026, volta a exibir os dados certos.
5. **Temporada inexistente:** `season=2027` antes dos jogos existirem no upstream devolve 404 e o app mostra "temporada ainda sem jogos publicados" — sem cair para 2026.
6. **Idempotência do importador:** reimportar 2023 (ou qualquer temporada) não cria duplicatas.
7. **Congelamento:** após o apito inicial, nenhuma atualização posterior altera a previsão `LOCKED_AT_KICKOFF`.
8. **Adiamento e correção:** jogo adiado permanece revisável até o novo início; resultado corrigido pela fonte atualiza o resultado sem tocar no palpite congelado.
9. **Backtest walk-forward:** cada previsão histórica usa exclusivamente informações anteriores ao seu instante (sem vazamento de futuro). Métricas: acurácia, Brier Score, log loss, Macro-F1, calibração, separadas por casa/empate/fora. Nenhuma meta de acerto é prometida antes de medir.
10. **Build verde não basta:** cada mudança tem validação funcional e regressão das jornadas existentes (regra de qualidade de `ARQUITETURA_2027.md`).

### 8.2 O que fica bloqueado até os insumos externos aparecerem

| Bloqueio | Insumo necessário | Impacto enquanto não chega |
|---|---|---|
| Código do Worker | Código-fonte do Worker (só existe no painel da Cloudflare, segundo o usuário) ou acesso ao projeto Cloudflare | O padrão de temporada sem parâmetro (§2.2) não pode ser confirmado nem corrigido; rotas ocultas, cache e tratamento de erros no Worker não podem ser auditados; o contrato pode ser desenhado, mas a parte do Worker não pode ser implantada com segurança |
| Regras do Firestore | Exportação das regras atuais do Firebase Console (Firestore > Regras) | As regras das coleções 2027 (§4.5) não podem ser escritas com segurança; não dá para garantir que dados de usuário não vazam nem que 2026 fica intacto |
| Temporada 2022 | Aprovação do usuário para importar 2022 pela fonte gratuita encontrada (§6.2) | A base nasce com 5 temporadas (2022–2026, 1.900 jogos) em vez de 4; sem a aprovação, vale a contingência (base a partir de 2023) |
| Provedor de contexto pré-jogo | Decisão do usuário (§7.3) e validação da fonte | A camada de desfalques/escalações fica reservada; o exemplo Flamengo x Mirassol não muda a probabilidade até haver fonte |
| Série A 2027 | Lista oficial dos 20 clubes da Série A 2027 (quando definida) | A lista de clubes e os IDs de escudos do app 2027 não podem ser fechados |

### 8.3 Próximos passos (ordem)

1. Usuário revisa e aprova (ou corrige) este contrato — em especial a importação de 2022 pela fonte gratuita (§6.2).
2. Usuário fornece o código do Worker (copiado do painel da Cloudflare) e exporta as regras do Firestore.
3. Com esses insumos, confirmar o padrão de temporada do Worker e escrever as regras 2027.
4. Implementar o importador histórico idempotente 2022–2026 (2022 via API-Football, ainda em 2026; validado contra openfootball e BCAS).
5. Implementar snapshots + processamento incremental; o app passa a ler previsões prontas.
6. Backtest walk-forward com métricas; só então falar em meta de acerto.
7. Previsões versionadas + congelamento no apito inicial.
8. Integrar o provedor de cenário atual, quando decidido.
9. Adaptar o Android 2027 (textos, caches, clubes, ranking, identidade "Profeta") — sempre na `develop/2027`, sem tocar na `main`.
10. Testes de isolamento (§8.1) e, só depois, AAB, Play Console e publicação — após aprovação do responsável.

---

## Fontes

- `docs/ARQUITETURA_2027.md` (develop/2027)
- `docs/DIAGNOSTICO_INICIAL_2027.md` (develop/2027)
- `docs/ARQUITETURA_MOTOR_INCREMENTAL_2027.md` (develop/2027)
- `docs/CONFIGURAR_RANKING.md` (develop/2027)
- `auditoria-develop-2027.md` (2026-12-04)
- `auditoria-worker-firestore-2027.md` (2026-12-04)
