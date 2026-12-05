# Snapshots incrementais no servidor — relatório

Data: 2026-12-04. Projeto: Brasileirão o Profeta 2027. Branch de trabalho:
`develop/2027` (nunca `main`); branch da entrega: `snapshots-incrementais`
(PR #4, mergeado em 2026-12-04, commit `aee14c3`; workflow criado pela
interface web, commit `f0ccba0`). Nada foi escrito no Firestore — tudo
abaixo é código + validação offline + deploy preparado.

## 1. Decisão de arquitetura

**O cálculo vive num job do GitHub Actions com Admin SDK** (mesmo padrão
dos importadores e do ranking diário), que consolida o snapshot ao fim de
cada rodada e grava as previsões prontas. O Worker (Cloudflare) continua
sendo só leitura de partidas; o app lê as previsões prontas direto do
Firestore (já lê `rankings/2026` e `users/` assim).

A especificação (`docs/ARQUITETURA_MOTOR_INCREMENTAL_2027.md`) não fixa o
hospedeiro — diz apenas "preparar as previsões fora do Android" (§1) e
"o servidor grava previsões; o app tem somente leitura" (§8). O job foi
escolhido porque:

- é o padrão já provado no projeto (importações de 2022–2026 e ranking
  usam Actions + Admin SDK via o segredo `FIREBASE_SERVICE_ACCOUNT_JSON`);
- as regras do Firestore não cobrem `seasons/` (auditoria de 2026-12-04),
  então só o Admin SDK pode gravar lá — o Worker, além de não ter o SDK,
  exigiria uma credencial nova em código que hoje só existe no painel da
  Cloudflare, sem versão;
- o job é idempotente e agendável, e o custo por rodada é trivial
  (ver §5).

**Desvios da especificação — registrados, não seguidos às cegas:**

| Ponto da especificação | O que foi implementado | Motivo |
|---|---|---|
| §3 "Atualizar apenas os jogos afetados e os estados posteriores necessários" | Atualização em **granularidade de rodada**: aplica-se a rodada inteira (10 jogos) ou nada; o reprocessamento começa na primeira rodada afetada | Aplicar jogo a jogo no meio da rodada quebraria a prova de equivalência do backtest (variante A aplica a rodada inteira; o corte por rodada é o que foi medido com diff 0,000000). A granularidade de rodada já é 2.624× mais leve que o replay — o ganho extra de granularidade por jogo não compensa perder a equivalência provada. |
| §2.2 "forma recente (últimos 5 e 10 jogos)" | Forma: **últimos 5** (`last5`); gols: **últimos 8** em casa/fora (`last8Home`/`last8Away`). Não há deque de últimos 10 | O motor portado do Kotlin usa last5 para o fator de forma e last8 para gols esperados; não existe "últimos 10" no motor. Adicionar um deque que o motor não lê seria peso morto no snapshot. |
| §2.2 "descanso entre partidas e sequência de jogos" | `restDaysSinceLastMatch` e `lastMatchDate` no team-state, **só informativos** — o motor não usa descanso no cálculo | O motor (Kotlin e backtest) não pondera descanso; incluí-lo no cálculo sem validação seria mudar o modelo sem medir. O campo fica disponível para uma futura versão validada. |
| §2.2 "tamanho da amostra e nível de confiança" | `games` (jogos do time) e `sampleSize` (total de jogos no estado) no team-state; **sem campo de confiança** | Não há estimativa de confiança no motor atual; inventar uma seria número sem lastro. (Caveat: `sampleSize` é o total da liga no estado — 1.900 ao fim de 2026 — e não a amostra do time; a amostra do time é `games`.) |
| §5 nomes lógicos de coleções | Mapeados para a hierarquia canônica do contrato (`seasons/{season}/`, ver §2) | A própria §5 diz que os nomes são "contratos lógicos, não caminhos Firestore já implantados", e o contrato de temporada aprovado por Valdir em 2026-12-04 define `seasons/{season}/` como estrutura única. |
| §4 estados `CONTEXT_UPDATED` e `LINEUP_CONFIRMED` | **Não implementados neste pipeline** — só `PREVIEW_INITIAL` e `LOCKED_AT_KICKOFF` | Dependem da camada de contexto (§2.3: lesões, suspensões, convocações, escalações), que é outra frente (validação da API-Football + piloto Transfermarkt, em andamento). O modelo de versões já suporta novas versões: quando o contexto existir, ele gera uma nova versão e move o ponteiro `official` — sem mudar o esquema. |
| §7 consumo pelo Android | **Feito no PR #7** (mergeado em 2026-12-04, commit `123f195`): o app lê `predictions/.../official/current` em vez de calcular, com fallback local. |

## 2. Esquema de dados (contrato `seasons/{season}/`)

- `seasons/{season}/round-stats/{editionId}_{round}` — snapshot da rodada:
  `state` (ratings Elo, draws/total, médias da liga, last5/last8, h2h,
  pontos por time, jogos aplicados), `stateHash` (sha256 canônico do
  estado), `prevStateHash`, `inputHash`, `gamesApplied` (10 matchIds),
  `status` (`closed`/`preseason`), `motorVersion`, `pipelineVersion`.
  Rodada **0** = preseason: o estado final da temporada anterior, gravado
  uma vez no bootstrap entre temporadas.
- `seasons/{season}/team-states/{editionId}_{teamSlug}_{round}` — projeção
  por time e rodada: `elo`, `games`, `points`, `formLast5`, `formFactor`,
  `homeGames`/`awayGames`, `attackHome`/`defenceHome`/`attackAway`/
  `defenceAway`, `restDaysSinceLastMatch`, `lastMatchDate`, `sampleSize`.
- `seasons/{season}/predictions/{editionId}_{matchId}/versions/{versionId}`
  — versão imutável: `probs` (Elo 1X2, soma 100%), `poissonProbs`,
  `blendProbs`, `score` (placar alinhado ao 1X2 do Elo), `expectedGoals`,
  `targetOutcome`, `generatedFromRound`, `dataVersion` (= hash do estado
  que a gerou), `modelVersion`, `generatedAt`. `versionId` =
  `r{rodadaDeOrigem}-{hashDoEstado[:8]}`.
- `seasons/{season}/predictions/{editionId}_{matchId}/official/current` — ponteiro:
  `currentVersion`, `status` (`PREVIEW_INITIAL` → `LOCKED_AT_KICKOFF`),
  `frozenVersion`, `frozenAt`, `updatedAt`. **Versão congelada nunca é
  reescrita.**
- `seasons/{season}/processing/{editionId}` — controle: última rodada
  consolidada, hash do estado, `inputHash` por rodada, versões do
  motor/pipeline.

Nada de 2026 é tocado: em produção, o job só escreve sob `seasons/2027/`.
O bootstrap usa o estado final de 2026 apenas como leitura.

## 3. Regra de atualização

1. Carrega o snapshot da rodada anterior (ou o preseason, rodada 0).
2. Aplica **somente os 10 jogos da rodada**, em ordem cronológica.
3. `inputHash = sha256(hash do estado anterior + placares da rodada)`:
   reexecutar com a mesma entrada é no-op (a rodada é pulada como
   "idêntica" e o job segue para a próxima).
4. Gera as previsões da próxima rodada a partir do novo snapshot. Jogos
   já iniciados ou já congelados nunca ganham nova versão.
5. Congela (`LOCKED_AT_KICKOFF`) as previsões cujos jogos já começaram.

**Jogo adiado:** a rodada fica aberta (não consolida) e o job para nela —
as rodadas seguintes dependem desta. As previsões da próxima rodada são
geradas a partir do **último snapshot consolidado**. Quando o jogo adiado
é disputado, a rodada fecha e as previsões dos jogos ainda não iniciados
ganham nova versão. Observação: enquanto a rodada está aberta, nenhuma
rodada posterior consolida, então o estado não muda — a previsão do jogo
adiado, gerada a partir do snapshot anterior, continua sendo a melhor
disponível até o novo apito (conforme §4 da especificação).

**Correção de resultado:** `--reprocess-from N` reprocessa da rodada N em
diante, a partir do snapshot da rodada N−1 — nunca a base inteira.
Previsões já congeladas (jogos que já começaram) são preservadas; as
futuras são regeneradas a partir do estado corrigido. Se a correção for
descoberta depois que as rodadas futuras já começaram, as previsões
congeladas ficam como estão (são o registro oficial) e só os snapshots
são corrigidos para as rodadas seguintes.

**Corte por rodada, não por data:** reproduz a variante A do backtest
exatamente. Um jogo adiado entra no snapshot da sua rodada, mesmo que
tenha sido disputado depois de jogos da rodada seguinte — é o
comportamento que o backtest validou.

## 4. Validação offline

`validar_offline.py` — 14 verificações, **14/14 passando**, sobre a base
local 2022–2026 (1.900 jogos, a mesma já no Firestore). Roda em ~35 s,
sem tocar no Firestore nem na rede. Resultado completo em
`validacao/resultados-validacao.json`.

| Verificação | Resultado |
|---|---|
| Referência variante A reconstruída em processo | 1.890 previsões (10 sem palpite na R1/2022, sem histórico) |
| Pipeline roda 2022–2026 (dry-run, relógio simulado por rodada) | 20,8 s; 8.843 docs; 1.890 previsões geradas |
| Equivalência campo a campo vs backtest (Elo, Poisson, blend, xG, placar, alvo) | **maior diferença = 0.0** (1.890/1.890 idênticas) |
| Métricas do pipeline vs backtest | 1X2 **915/1.890 (48,4%)**, placar exato **247/1.890 (13,1%)** — idênticas ao backtest |
| Round-trip dos snapshots (R10/R19/R38 × 5 temporadas) | 15/15: hash estável após serializar→desserializar→serializar; previsões da próxima rodada idênticas a partir do estado desserializado |
| Idempotência (reexecutar 2024 inteira) | 38/38 rodadas puladas como idênticas; 0 previsões regeneradas; versões e hash R38 inalterados |
| Correção de resultado — replay do zero | Atlético Goianiense 1×2 Criciúma → 2×1 (R10, 2024-06-19): snapshots R1–R9 iguais; R10–R38 diferentes; previsões até R10 iguais; ao menos uma previsão da R11 mudou |
| Correção de resultado — `--reprocess-from 10` no meio da temporada | Snapshots R10–R38 **iguais ao replay do zero**; R1–R9 intactos; R11 congelada preservada; previsões R12+ iguais ao replay |
| Jogo adiado (Flamengo × Cuiabá, R15/2024) | Rodada aberta detectada; previsões da R16 geradas da R14 e depois regeneradas da R15 |
| Congelamento final | 1.890/1.890 `LOCKED_AT_KICKOFF`, `frozenVersion == currentVersion` |
| Temporada vazia (ainda não começou) | CLI com JSON vazio e com jogos de outra temporada: **exit 0**, mensagem "Temporada 2027 ainda sem jogos — nada a consolidar", **0 escritas** (ver §9) |
| official/current no caminho live (regressão) | Cliente falso do Admin SDK + mini-consolidação live simulada (2024, R1–R2) via `FirestoreStore`: put/get em `.../official/current` ok; caminho antigo `.../official` rejeitado; **0 caminhos ímpares escritos**; 20 officials distintos em `official/current` (20 previsões geradas); 9 locks (Cuiabá × Vitória, adiado para 05/06, ainda não congelado — correto); caminho que o app lê existe; versions conferem (ver §10) |
| Custo e tamanho | ver §5 |

Detalhe da validação: o relógio (`now`) é simulado por rodada — para
consolidar a rodada R, `now` = 1 minuto antes do primeiro apito da rodada
R+1 (última rodada: 1 dia após o último apito). Sem isso, o guarda de
kickoff pularia as previsões históricas (não se gera previsão retroativa).

## 5. Custo e tamanho (medidos, não estimados)

| Medida | Valor medido |
|---|---|
| Aplicações ao estado (5 temporadas) | **1.900** (10 por rodada) |
| Varreduras de histórico da variante B (app atual) | 4.985.400 |
| Fator de economia | **2.624× mais leve** |
| Docs por temporada (rodada fechada) | ~42 escritas: 1 round-stats + 20 team-states + 20 docs de previsão (10 versões + 10 officials) + 1 processing |
| Total de docs (5 temporadas, validação) | 8.843 (194 round-stats + 4.864 team-states + 1.890 versões + 1.890 officials + 5 processing) |
| Snapshot (round-stats) | média **148 KB**, máx **249 KB** (R38/2026) |
| Versão de previsão | média **1,11 KB** |
| Team-state | média **0,7 KB** |
| Tempo do drive completo offline | 20,8 s (5 temporadas, 190 rodadas) |

Duas observações sobre os tamanhos:

- O snapshot cresce ao longo das temporadas (média de 58 KB em 2022 para
  231 KB em 2026) porque o estado é **acumulativo**: carrega todos os
  times que já jogaram a Série A desde 2022 (20 → 30 times) e todos os
  pares de confronto direto. O teto do Firestore é 1 MB por documento —
  ao fim de 2026 estamos em 249 KB; a projeção para o fim de 2027 é
  ~270–290 KB. Sem risco no horizonte visível.
- O `team-states` também cresce pelo mesmo motivo (20 docs/rodada em
  2022 → 30 docs/rodada em 2026, um por time presente no estado, incluindo
  rebaixados). Otimização possível, não aplicada: gravar só os 20 times
  da temporada corrente (economizaria ~1.064 docs em 5 temporadas). Foi
  mantido o conjunto completo porque o app pode querer exibir o estado
  de um rebaixado, e o custo é baixo (0,7 KB/doc).

A estimativa do backtest (§7) era de ~98 KB por snapshot; o valor medido
(148 KB de média) é maior porque o documento carrega, além do estado
bruto, a lista de jogos aplicados e os metadados de controle. O número
que vale é o medido.

## 6. Plano de deploy passo a passo

Pré-requisito em aberto (fora deste pipeline): as partidas de 2027 em
`seasons/2027/matches` — o upstream ainda devolve 404 para `season=2027`,
então a primeira consolidação live só roda quando os jogos de 2027 forem
importados.

1. **Revisão** — os arquivos estão em `snapshots/` no workspace:
   `motor_incremental.py`, `consolidar_snapshots.py`, `validar_offline.py`,
   `README.md`, `snapshots-incrementais.md` (este relatório),
   `estado-final-2026.json`, `workflow-consolidar-snapshots.yml`.
2. **Branch + PR rascunho** — subir os scripts para a branch
   `snapshots-incrementais` (caminhos no repo: `scripts/snapshots/…`) e
   abrir PR **rascunho** para `develop/2027`. **Não fazer merge** sem a
   aprovação de Valdir.
3. **Workflow pela interface web** — o arquivo
   `.github/workflows/consolidar-snapshots.yml` **não pode ser criado pela
   API** (403 sem escopo workflow, verificado nas importações). Criar na
   branch `snapshots-incrementais` pela interface web (Actions > New
   workflow, ou Add file > Create new file) colando o conteúdo de
   `workflow-consolidar-snapshots.yml`.
4. **Teste em dry-run** — após o merge do PR, disparar o workflow
   manualmente (`mode=consolidate`, `dry_run=true`, season 2027): ele
   deve terminar sem escrever nada e sem erro. **Ocorrido no merge do
   PR #4:** a execução disparada pelo push falhou (run 47427895459,
   19 s) com `ERRO: nenhum jogo da temporada 2027 encontrado` (exit 1)
   — o script tratava temporada sem jogos como erro. Corrigido na v1.1
   (ver §9): temporada vazia encerra com sucesso e 0 escritas.
5. **Bootstrap da temporada** — uma única vez, antes da R1 de 2027,
   dispatch com `mode=preseason` e `dry_run=false`: grava o snapshot da
   rodada 0 a partir de `scripts/snapshots/estado-final-2026.json`
   (estado validado após a R38 de 2026, hash `fc813886…`). Conferir no
   Console: `seasons/2027/round-stats/brasileirao-serie-a-2027_0`.
6. **Primeira consolidação live** — depois que os jogos de 2027 forem
   importados e a R1 fechar, dispatch com `mode=consolidate`,
   `dry_run=false`. Conferir: `round-stats/..._1`, 20 team-states e as
   10 previsões da R2 em `predictions/.../official/current` (`PREVIEW_INITIAL`).
7. **Operação** — dispatch manual após cada rodada (ou agendamento,
   ver abaixo). O job é idempotente: reexecutar é seguro.

**Sobre o agendamento:** o workflow inclui `schedule` diário (06:00 UTC
= 03:00 em Brasília), mas o GitHub só executa workflows agendados a
partir da **branch padrão** do repo (`main`). Enquanto o arquivo viver
só na `develop/2027`, o agendamento **não dispara** — a consolidação é
manual por dispatch. Quando a edição 2027 virar a branch padrão (ou
este arquivo for levado para a `main`, decisão de Valdir), o agendamento
passa a funcionar sem nenhuma mudança no YAML. O dispatch manual e o
push (dry-run, para validar os scripts) funcionam a partir de qualquer
branch.

**Segurança do workflow:** por padrão nada escreve — push roda em
dry-run, dispatch manual só escreve com `dry_run=false`, e o agendamento
é o único caminho automático para live. `cancel-in-progress: false`
(nunca cancela uma consolidação no meio) e `concurrency` única (uma
execução por vez).

## 7. O que falta para ligar em produção

- [ ] Partidas de 2027 em `seasons/2027/matches` (importação futura; o
      upstream ainda não serve `season=2027`).
- [ ] Regras de leitura de `seasons/` no Firestore para o app (o app lê
      direto; as regras atuais não cobrem `seasons` — item separado,
      já auditado).
- [ ] Decisão sobre o agendamento (dispatch manual até o workflow chegar
      à branch padrão, ou levar só o workflow para a `main`).
- [x] O app 2027 passar a ler `predictions/.../official/current` — feito no PR #7 (mergeado em 2026-12-04, commit `123f195`), com fallback local.
- [ ] Camada de contexto (§2.3 da especificação: desfalques, convocações,
      escalações) para gerar versões `CONTEXT_UPDATED`/`LINEUP_CONFIRMED`
      — frente separada, em andamento (API-Football + Transfermarkt).
- [ ] (Opcional) `team-states` só com os 20 times da temporada corrente.
- [ ] (Opcional) Re-testar o decaimento de 25% do rating entre temporadas
      após 2027 (fio solto do backtest: +12 jogos, p=0,149 — não adotado).

## 8. Arquivos entregues

- `snapshots/motor_incremental.py` — motor + estado serializável.
- `snapshots/consolidar_snapshots.py` — o job (CLI: `--season`,
  `--fonte json|firestore`, `--end-round`, `--reprocess-from`,
  `--state-file`, `--write-preseason`, `--live`, `--now`).
- `snapshots/validar_offline.py` — validação (14/14 passando).
- `snapshots/validacao/resultados-validacao.json` — números da validação.
- `snapshots/estado-final-2026.json` — estado validado p/ o bootstrap.
- `snapshots/workflow-consolidar-snapshots.yml` — workflow pronto p/ colar.
- `snapshots/README.md` — como rodar, reprocessar e corrigir.
- `snapshots/snapshots-incrementais.md` — este relatório.

## 9. Ajuste pós-merge: temporada vazia não é erro (v1.1, 2026-12-04)

O merge do PR #4 (commit `aee14c3`) disparou o workflow em dry-run e a
execução #1 falhou em 19 s (run 47427895459): `ERRO: nenhum jogo da
temporada 2027 encontrado`, exit 1. A temporada 2027 ainda não tem jogos
— não é falha de leitura nem de credencial, é só uma temporada que ainda
não começou. O comportamento certo é encerrar com sucesso e sem escrever
nada.

**Mudança (`consolidar_snapshots.py`, `PIPELINE_VERSION` v1.1):**

- `main()`: quando a lista de jogos da temporada fica vazia (qualquer
  fonte — Firestore ou JSON), imprime `Temporada {season} ainda sem
  jogos — nada a consolidar.` + relatório JSON com
  `"status": "empty-season"`, `docsWritten: 0`, e retorna (exit 0).
- `consolidate_season()`: guarda no início — chamada direta com lista
  vazia devolve o mesmo relatório `empty-season`, sem tocar no store.
- **O que continua sendo erro (exit 1):** falha de leitura da fonte,
  credencial inválida, `--fonte json` sem `--arquivo`, temporada
  inválida — e rodada com número de jogos diferente de 10 quando a base
  tem jogos (base incompleta, não temporada vazia).

**Validação:** `validar_offline.py` ganhou a verificação 9
(`temporada_vazia`): CLI em subprocesso com JSON vazio e com o JSON de
2026 pedindo `--season 2027` — exit 0, mensagem clara, **0 arquivos
escritos** nos dois casos. As 12 verificações anteriores continuam
passando sem mudança (equivalência 0,0 em 1.890/1.890; 48,4% 1X2;
13,1% placar). **13/13 passando.** Teste explícito da CLI em dry-run
(`--season 2027 --fonte json` com JSON vazio) confirmado à parte:
exit 0, mensagem clara, 0 escritas. O caminho `--fonte firestore` não
foi executável offline (exige credencial), mas o guarda fica depois do
carregamento — é o mesmo ramo para as duas fontes.

**Entrega:** branch `ajuste-temporada-vazia` (a partir da `develop/2027`)
+ PR rascunho para `develop/2027`, sem merge. Depois do merge, o
dry-run do workflow deve passar com a mensagem de temporada vazia.

## 10. Correção do ponteiro `official` → `official/current` (v1.2, 2026-12-04)

**O bug:** o pipeline gravava/lia o ponteiro da previsão vigente em
`seasons/{season}/predictions/{editionId}_{matchId}/official` — um caminho
com **5 segmentos**, que não é um documento Firestore válido (documento
precisa de número par de segmentos: coleção/documento/...). O
`FirestoreStore._ref` faz `parts[i + 1]` em passos de 2 e quebra com
`IndexError` nesse caminho, na primeira escrita/leitura live — nas 3
ocorrências: escrita em `build_prediction_docs`, leitura em
`generate_next_round_predictions` e leitura/escrita em
`lock_due_predictions`. Só não apareceu porque a validação offline usa
`DryRunStore` (arquivos), que aceita qualquer caminho.

**A correção (`consolidar_snapshots.py`, `PIPELINE_VERSION` v1.2):**
`f"{base}/official"` → `f"{base}/official/current"` nas 3 ocorrências
(`build_prediction_docs`, `generate_next_round_predictions`,
`lock_due_predictions`). O caminho corrigido é exatamente o que o app lê:
`PrevisoesProntas.kt` faz
`previsoes.collection("official").document("current")` (PR #7, mergeado
em 2026-12-04, commit `123f195`). Defesa extra: `_ref` agora rejeita
caminhos com nº ímpar de segmentos com `ValueError` e mensagem clara, em
vez de `IndexError` dentro do loop.

**O que não muda:** nenhum número do backtest e nenhum outro aspecto do
esquema — só o sufixo `/current` no documento do ponteiro. O documento
continua com os mesmos campos (`currentVersion`, `status`,
`frozenVersion`, `frozenAt`, `updatedAt`).

**Validação:** `validar_offline.py` ganhou a verificação 10
(`official_current_live`): cliente falso do Admin SDK (só
collection/document/batch) + mini-consolidação live simulada (2024,
R1–R2) via `FirestoreStore` — put/get em `.../official/current` ok,
caminho antigo rejeitado com `ValueError`, **0 caminhos ímpares
escritos**, 20 officials distintos em `official/current` (20 previsões
geradas), 9 locks (Cuiabá × Vitória, adiado para 05/06/2024, ainda não
congelado — correto, o apito é depois do primeiro apito da R3), caminho
que o app lê existe e cada `currentVersion` confere com um documento em
`versions/`. Os leitores de officials do validador passaram a ler
`predictions/*/official/current.json` (e `load_current_predictions`
ajustou o caminho das versões para `f.parent.parent / "versions"`).
**14/14 passando** (equivalência 0,0 em 1.890/1.890; 48,4% 1X2;
13,1% placar — idênticos ao backtest).

**Entrega:** branch `correcao-official-current` (a partir da
`develop/2027`) + PR rascunho para `develop/2027`, sem merge. Depois do
merge, a primeira consolidação live deixa de falhar no ponteiro. O
contrato (`contrato-temporada-2027.md` §4.3) e o README foram atualizados
para `.../official/current`.

## 11. O processing doc do importador quebra o live: `KeyError: 'rounds'` (v1.3, 2026-12-05)

**O bug:** o `consolidate_season` carregava o documento de processamento
com `processing = store.get(proc_path) or {default com "rounds": {}}` —
o default só vale quando o documento **não existe**. Mas no Firestore o
documento `seasons/{season}/processing/{editionId}` **já existe** no
formato do importador (`gravar_firestore.py`, `montar_processing`:
`competitionId/season/editionId/importador/totalJogos/rodadas/
fontePrincipal/fonteValidacao/dataImportacao/ultimaImportacao/
importadoEm`), **sem** as chaves do pipeline (`rounds`,
`lastConsolidatedRound`, `lastStateHash`). O primeiro acesso a
`processing["rounds"]` (linha 538) quebrava com `KeyError` antes de
processar qualquer rodada. Foi exatamente o que derrubou a execução
live de 2026 (run 47516635743, 2026-12-05 08:51 -03, 23 s, exit 1) —
**nada foi escrito no Firestore por ela**. O dry-run da mesma manhã
(run 47516236198, Success em 18 s) passava porque o `DryRunStore`
começa vazio e cai no default; a validação offline passava pelo mesmo
motivo (nunca exercitou um processing doc preexistente no formato do
importador). Segundo bug da mesma família do §10: o caminho live só
aparece quando há dado real no Firestore.

**A correção (`consolidar_snapshots.py`, `PIPELINE_VERSION` v1.3):**
logo após carregar o documento, normalizar com `setdefault` para as
chaves do pipeline (`competitionId`, `season`, `editionId`,
`lastConsolidatedRound` 0, `lastStateHash` None, `rounds` {},
`motorVersion`, `pipelineVersion`), **preservando os campos do
importador** que já existirem. Isso corrige também os outros acessos
diretos ao documento (ramo `reprocess_from`, linha ~481, e
`lastConsolidatedRound`, linha ~554) sem tocar neles. Quando o documento
não existe, o comportamento não muda (o default atual continua valendo).

**Número certo de escritas para 2026: 799, não ~1.600.** O dry-run de
2026 registrou `docsWritten` 799 (21 por rodada: 1 round-stats + 20
team-states, × 38, + 1 processing) e `predictionsGenerated` **0** — e
isso está correto por design: `generate_next_round_predictions` pula
jogos cujo apito já passou ("não gera previsão retroativa") e todos os
380 jogos de 2026 já aconteceram. A estimativa antiga (~42 escritas por
rodada, ~1.600 na temporada) contava 20 docs de previsão por rodada que
numa temporada encerrada não existem. O live de 2026 continua valendo
como validação do caminho live (round-stats + team-states +
processing), mas **não cria documentos em `seasons/2026/predictions`**
— o caminho rápido do app só passa a valer de fato quando houver jogos
futuros (2027).

**Validação:** `validar_offline.py` ganhou a verificação 11
(`processing_doc_importador`): cliente falso do Admin SDK com o
processing doc pré-populado no formato exato do importador (os 9 campos
de `montar_processing` + `importadoEm`, sem as chaves do pipeline) e
mini-consolidação live simulada (2026, R1) via `FirestoreStore`, nos
dois caminhos — normal e `reprocess_from=1`: sem `KeyError`, R1 com
status `closed`, `lastConsolidatedRound` 1, `rounds["1"]` registrado,
10 previsões da R2 geradas, `docsWritten` 42 (21 + 2×10 + 1) e os campos
do importador intactos (`importador`, `totalJogos` 380, `rodadas` 38,
`fontePrincipal`). Prova de que o check pega o bug: rodando o mesmo
cenário contra a v1.2 (bloco do fix removido), dá `KeyError: 'rounds'`
— o erro do live. **15/15 passando** (equivalência 0,0 em 1.890/1.890;
48,4% 1X2; 13,1% placar — idênticos ao backtest).

**Entrega:** branch a partir da `develop/2027` + PR rascunho para
`develop/2027`, sem merge. Depois do merge, disparar novamente o live
de 2026 (season 2026, mode consolidate, end_round 38, dry_run false)
e conferir `seasons/2026/predictions` — que seguirá vazia por desenho
(ver acima); a conferência que vale é `round-stats`, `team-states` e o
`processing` com as 38 rodadas.
