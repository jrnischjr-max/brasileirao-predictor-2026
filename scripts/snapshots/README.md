# Snapshots incrementais — motor 2027 no servidor

O estado por rodada com previsões prontas, do jeito que o backtest provou
(`../backtest/backtest-2022-2026.md` §5–§7): em vez de o app reconstruir o
histórico a cada palpite, um job consolida o snapshot ao fim de cada rodada e
o app lê as previsões prontas no Firestore.

## Arquitetura (decisão)

- **O cálculo vive num job do GitHub Actions** (mesmo padrão dos
  importadores e do ranking diário), com Admin SDK via o segredo
  `FIREBASE_SERVICE_ACCOUNT_JSON`. O Worker (Cloudflare) continua sendo só
  leitura de partidas — colocar o Firestore nele exigiria uma credencial
  nova em código que hoje só existe no painel da Cloudflare, sem versão.
- **O app lê direto do Firestore** (já lê `rankings/2026` e `users/` assim).
  Depende das regras de leitura de `seasons/` — item separado, ainda
  pendente (ver `../auditoria-worker-firestore-2027.md`).
- **Corte por rodada, não por data** — reproduz a variante A do backtest
  exatamente (a prova de equivalência foi medida assim; o corte por data
  seria outro motor).

## Arquivos

| Arquivo | Papel |
|---|---|
| `motor_incremental.py` | Porte fiel do motor (`backtest.py`): Elo k=20, mando 65, taxa de empate suavizada, Poisson para o placar; `IncrementalState` serializável (`to_dict`/`from_dict`, `state_hash()`). Dixon-Coles excluído (código morto no caminho oficial). |
| `consolidar_snapshots.py` | O job: carrega o snapshot anterior, aplica só os 10 jogos da rodada, consolida round-stats + team-states, gera as previsões da próxima rodada (PREVIEW_INITIAL) e congela no kickoff (LOCKED_AT_KICKOFF). |
| `validar_offline.py` | Validação offline (12 verificações, todas passando — ver `validacao/resultados-validacao.json`). |
| `estado-final-2026.json` | Estado validado após a R38 de 2026 (hash `fc813886…`, 1.900 jogos) — entrada do bootstrap da temporada 2027. |
| `workflow-consolidar-snapshots.yml` | Workflow do GitHub Actions **pronto para colar pela interface web** (não pode ser criado pela API — 403 sem escopo workflow). |
| `snapshots-incrementais.md` | Relatório completo (decisão, esquema, validação, deploy). |
| `validacao/` | Saída da validação offline (docs gerados + `resultados-validacao.json`). |

## Esquema no Firestore (contrato `seasons/{season}/`)

- `seasons/{season}/round-stats/{editionId}_{round}` — snapshot da rodada:
  `state` (ratings, draws/total, médias da liga, last5/last8, h2h, pontos),
  `stateHash`, `prevStateHash`, `inputHash`, `gamesApplied`, `status`.
  Rodada **0** = preseason (estado final da temporada anterior).
- `seasons/{season}/team-states/{editionId}_{teamSlug}_{round}` — projeção
  por time (rating, pontos, jogos, forma, dias de descanso).
- `seasons/{season}/predictions/{editionId}_{matchId}/versions/{versionId}`
  — uma versão por (rodada de origem, hash do estado): `probs` (Elo 1X2),
  `poissonProbs`, `blendProbs`, `score`, `expectedGoals`, `targetOutcome`,
  `generatedFromRound`, `dataVersion` (= hash do estado).
- `seasons/{season}/predictions/{editionId}_{matchId}/official/current` — ponteiro
  `currentVersion` + `status` (`PREVIEW_INITIAL` → `LOCKED_AT_KICKOFF`,
  com `frozenVersion`/`frozenAt`). **Versão congelada nunca é reescrita.**
- `seasons/{season}/processing/{editionId}` — controle: última rodada
  consolidada, hash do estado, `inputHash` por rodada.

## Regra de atualização

1. Carrega o snapshot da rodada anterior (ou o preseason, rodada 0).
2. Aplica **somente os 10 jogos da rodada**, em ordem cronológica.
3. `inputHash = sha256(hash do estado anterior + placares da rodada)`:
   reexecutar com a mesma entrada é no-op (rodada pulada como idêntica).
4. Gera as previsões da próxima rodada a partir do novo snapshot.
   Jogos já iniciados ou já congelados nunca ganham nova versão.
5. Congela (`LOCKED_AT_KICKOFF`) as previsões cujos jogos já começaram.

**Jogo adiado:** a rodada fica aberta (não consolida) e o job para nela;
as previsões da próxima rodada são geradas a partir do último snapshot
consolidado. Quando o jogo adiado é disputado, a rodada fecha e as
previsões dos jogos ainda não iniciados ganham nova versão.

**Correção de resultado:** `--reprocess-from N` reprocessa da rodada N em
diante, a partir do snapshot da rodada N−1 — nunca a base inteira.
Previsões já congeladas (jogos que já começaram) são preservadas; as
futuras são regeneradas a partir do estado corrigido.

## Como rodar

```bash
# Dry-run offline (padrão: não escreve em lugar nenhum), temporada 2024, R1-R2:
python3 consolidar_snapshots.py --season 2024 --fonte json \
  --arquivo ../importacao-2023-2026/api-football-2024.json \
  --out-dir /tmp/snap2024 --end-round 2 \
  --now 2024-04-15T23:00:00-03:00

# Live (escreve no Firestore via Admin SDK; a credencial vem do ambiente):
export FIREBASE_SERVICE_ACCOUNT_JSON="$(cat /caminho/da/chave.json)"
python3 consolidar_snapshots.py --season 2027 --fonte firestore --live

# Bootstrap entre temporadas (uma vez, antes da R1): grava o snapshot da
# rodada 0 a partir do estado final da temporada anterior:
python3 consolidar_snapshots.py --season 2027 --write-preseason \
  --state-file estado-final-2026.json --live

# Reprocessar a partir da rodada 10 (correção de resultado):
python3 consolidar_snapshots.py --season 2027 --fonte firestore \
  --reprocess-from 10 --live

# Validação offline completa (15 verificações, ~35 s):
python3 validar_offline.py
```

Temporada ainda sem jogos (ex.: 2027 antes da R1): o job encerra com
sucesso (exit 0) e sem escrever nada — não é erro (v1.1).

Documento de processamento preexistente no formato do importador
(`seasons/{season}/processing/{editionId}` sem as chaves do pipeline):
o `consolidate_season` normaliza com `setdefault` e preserva os campos
do importador — não quebra com `KeyError: 'rounds'` no live (v1.3).

Número de escritas do live numa temporada encerrada (ex.: 2026): 799
(21 por rodada — 1 round-stats + 20 team-states — × 38, + 1
processing) e 0 previsões, porque não se gera previsão retroativa para
jogos cujo apito já passou. A estimativa antiga de ~1.600 contava 20
docs de previsão por rodada que numa temporada encerrada não existem.

Sem `--now`, o instante de referência é "agora" — em dados históricos,
todas as previsões seriam puladas pelo guarda de kickoff (não se gera
previsão retroativa). Por isso a validação simula o relógio por rodada.

## Deploy (resumo — passo a passo em `snapshots-incrementais.md` §6)

1. Subir os scripts para a branch `snapshots-incrementais` e abrir PR
   **rascunho** para `develop/2027` (sem merge).
2. Criar `.github/workflows/consolidar-snapshots.yml` **pela interface web**
   na mesma branch, colando `workflow-consolidar-snapshots.yml`.
3. Após aprovar e mergear o PR: dispatch manual `mode=preseason` (uma vez)
   e depois `mode=consolidate` (dry-run primeiro, depois live).
4. O agendamento diário só dispara quando o workflow estiver na branch
   padrão (`main`); até lá, a consolidação é manual por dispatch.

## O que falta para ligar em produção

- As partidas de 2027 em `seasons/2027/matches` (o upstream ainda devolve
  404 para `season=2027`).
- Regras de leitura de `seasons/` no Firestore para o app (item separado).
- Decisão sobre o agendamento: manual por dispatch até o workflow chegar
  à branch padrão, ou levar só o workflow para a `main`.
- O app passar a ler `predictions/.../official/current` em vez de calcular
  (PR #7, mergeado em 2026-12-04) — com fallback local quando não há
  previsão pronta. Para o caminho rápido valer, faltam: regras de leitura
  de `seasons/` no Firestore e popular as previsões com o consolidate live.
