#!/usr/bin/env python3
"""Consolida snapshots incrementais por rodada e gera previsões prontas.

Job do servidor do Profeta 2027 (prioridade 4 da auditoria; especificação em
docs/ARQUITETURA_MOTOR_INCREMENTAL_2027.md; contrato em
contrato-temporada-2027.md §4.3 e §7.2).

O que faz, por temporada:
  1. Carrega o snapshot da rodada anterior (ou o estado inicial da temporada).
  2. Aplica SOMENTE os 10 jogos da rodada, em ordem cronológica — nunca
     reconstrói o histórico. Consolidar a rodada R é função pura de
     (snapshot R-1, jogos da rodada R): reaplicar não duplica o efeito.
  3. Consolida o snapshot da rodada em
     seasons/{season}/round-stats/{editionId}_{round} e a projeção por time
     em seasons/{season}/team-states/{editionId}_{teamSlug}_{round}.
  4. Gera as previsões da próxima rodada em
     seasons/{season}/predictions/{editionId}_{matchId}/versions/{version}
     (PREVIEW_INITIAL) e o documento .../official/current correspondente.
     (O ponteiro vive em `official/current`, não em `official`: um caminho
     com 5 segmentos não é um documento Firestore válido, e o `_ref` do
     FirestoreStore quebra com IndexError — é o que o app lê, ver
     PrevisoesProntas.kt.)
  5. Congela no início de cada jogo: previsões cujo apito já passou viram
     LOCKED_AT_KICKOFF (versão + timestamp) e nunca mais são reescritas.

Regras de produção (validadas offline em validar_offline.py):
  - Rodada só é consolidada quando os 10 jogos estão FINISHED. Rodada
    incompleta (jogo adiado) fica aberta; a próxima rodada usa o último
    snapshot consolidado — exatamente o corte por rodada do backtest, cuja
    diferença de acurácia medida contra o corte por data foi zero.
  - Jogo adiado entra no snapshot da SUA rodada quando for disputado. Se a
    rodada seguinte já teve previsões geradas do snapshot anterior, as
    previsões de jogos ainda não iniciados ganham nova versão; as já
    congeladas (LOCKED_AT_KICKOFF) não são tocadas.
  - Correção de resultado: reprocessar a partir da primeira rodada afetada
    (--reprocess-from N). Snapshots anteriores não mudam; o estado é
    reconstruído do snapshot N-1 (ou por replay, se ele não existir).
  - Idempotência: cada rodada carrega o hash da entrada (estado anterior +
    resultados). Reexecutar o job com a mesma entrada não regrava nada.

Fontes de jogos:
  - --fonte json --arquivo <caminho>: arquivo local validado (offline, testes,
    bootstrap histórico 2022-2026).
  - --fonte firestore (padrão em produção): lê seasons/{season}/matches.

Escrita:
  - Padrão é --dry-run: gera os documentos como JSON sob --out-dir, espelhando
    os caminhos do Firestore, sem tocar em nada e sem precisar de credencial.
  - --live grava de fato no Firestore via Admin SDK (conta de serviço), no
    mesmo padrão de gravar_firestore.py. Credencial NUNCA embutida: variável
    de ambiente FIREBASE_SERVICE_ACCOUNT_JSON, --service-account <arquivo> ou
    GOOGLE_APPLICATION_CREDENTIALS.

Uso:
  # offline, temporada 2024 inteira, a partir do zero
  python consolidar_snapshots.py --season 2024 --fonte json \\
      --arquivo ../importacao-2023-2026/api-football-2024.json --dry-run
  # produção (GitHub Actions): consolida as rodadas encerradas de 2027
  python consolidar_snapshots.py --season 2027 --fonte firestore --live
  # reprocessar a partir da rodada 10 (correção de resultado)
  python consolidar_snapshots.py --season 2027 --fonte firestore --live \\
      --reprocess-from 10
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import unicodedata
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from motor_incremental import IncrementalState, Match, MOTOR_VERSION  # noqa: E402

COMPETITION_ID = "brasileirao-serie-a"
PIPELINE_VERSION = "consolidar_snapshots.py v1.3"
JOGOS_POR_RODADA = 10
RODADAS_POR_TEMPORADA = 38
BATCH_LIMIT = 450  # abaixo do limite de 500 do Firestore por batch

# Timezone dos jogos (America/Sao_Paulo, sem horário de verão desde 2019).
TZ = timezone.utc  # os horários do JSON são locais; o lock usa datas, ver nota
LOCAL_OFFSET = "-03:00"


def falhar(mensagem: str) -> str:
    print(f"ERRO: {mensagem}", file=sys.stderr)
    raise SystemExit(1)


def slug_time(nome: str) -> str:
    """teamId estável: minúsculo, sem acento, espaços -> hífen."""
    sem_acento = unicodedata.normalize("NFKD", nome).encode("ascii", "ignore").decode()
    slug = re.sub(r"[^a-z0-9]+", "-", sem_acento.lower()).strip("-")
    return slug or "time"


def edition_id_for(season: int) -> str:
    return f"{COMPETITION_ID}-{season}"


def utcnow_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def kickoff_iso(data: str, hora: str | None) -> str:
    hora = hora or "00:00"
    return f"{data}T{hora}:00{LOCAL_OFFSET}"


def kickoff_dt(data: str, hora: str | None) -> datetime:
    """datetime ciente de fuso para comparar com o instante de lock."""
    from datetime import timedelta
    offset = timezone(timedelta(hours=-3))
    hora = hora or "00:00"
    return datetime.strptime(f"{data}T{hora}", "%Y-%m-%dT%H:%M").replace(tzinfo=offset)


# ---------------------------------------------------------------------------
# Carregamento de jogos
# ---------------------------------------------------------------------------
def load_matches_json(path: Path) -> list[Match]:
    data = json.loads(path.read_text(encoding="utf-8"))
    matches = []
    for j in data["jogos"]:
        matches.append(Match(
            season=j["season"], round_=j["round"], date=j["data"][:10],
            home=j["mandante"]["nome"], away=j["visitante"]["nome"],
            hg=j["placar"]["mandante"], ag=j["placar"]["visitante"],
            match_id=str(j["matchId"]), document_id=j.get("documentId"),
            kickoff=kickoff_iso(j["data"][:10], j.get("hora")),
            situacao=j.get("situacao", "FINISHED")))
    return matches


def load_matches_firestore(db, season: int) -> list[Match]:
    docs = db.collection("seasons").document(str(season)).collection("matches").stream()
    matches = []
    for doc in docs:
        j = doc.to_dict()
        placar = j.get("placar") or {}
        matches.append(Match(
            season=j.get("season", season), round_=j["round"], date=j["data"][:10],
            home=j["mandante"]["nome"], away=j["visitante"]["nome"],
            hg=placar.get("mandante"), ag=placar.get("visitante"),
            match_id=str(j.get("matchId", doc.id)), document_id=doc.id,
            kickoff=kickoff_iso(j["data"][:10], j.get("hora")),
            situacao=j.get("situacao", "FINISHED")))
    return matches


# ---------------------------------------------------------------------------
# Armazenamento de documentos (dry-run em arquivos / Firestore de verdade)
# ---------------------------------------------------------------------------
class DryRunStore:
    """Espelha os caminhos do Firestore em arquivos JSON. Também serve de
    memória para o validador offline."""

    def __init__(self, out_dir: Path):
        self.out_dir = out_dir
        self.docs: dict[str, dict] = {}
        self.written: list[str] = []

    def get(self, path: str):
        if path in self.docs:
            return self.docs[path]
        f = self.out_dir / (path + ".json")
        if f.exists():
            return json.loads(f.read_text(encoding="utf-8"))
        return None

    def put(self, path: str, doc: dict) -> None:
        self.docs[path] = doc
        f = self.out_dir / (path + ".json")
        f.parent.mkdir(parents=True, exist_ok=True)
        f.write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        self.written.append(path)

    def put_many(self, items: list[tuple[str, dict]]) -> None:
        for path, doc in items:
            self.put(path, doc)


class FirestoreStore:
    """Escrita real via Admin SDK, em batches. Leitura direta por documento."""

    def __init__(self, db):
        self.db = db
        self.written: list[str] = []

    def _ref(self, path: str):
        parts = path.split("/")
        if len(parts) % 2 != 0:
            # Documento Firestore precisa de nº par de segmentos
            # (coleção/documento/...). Um caminho ímpar (ex.: o antigo
            # `.../predictions/{doc}/official`, 5 segmentos) não é um
            # documento válido — falhar aqui, com mensagem clara, em vez de
            # IndexError dentro do loop.
            raise ValueError(
                f"caminho de documento inválido (nº ímpar de segmentos): {path}")
        ref = self.db.collection(parts[0]).document(parts[1])
        for i in range(2, len(parts), 2):
            ref = ref.collection(parts[i]).document(parts[i + 1])
        return ref

    def get(self, path: str):
        snap = self._ref(path).get()
        return snap.to_dict() if snap.exists else None

    def put(self, path: str, doc: dict) -> None:
        self._ref(path).set(doc, merge=False)
        self.written.append(path)

    def put_many(self, items: list[tuple[str, dict]]) -> None:
        batch = self.db.batch()
        count = 0
        for path, doc in items:
            batch.set(self._ref(path), doc, merge=False)
            count += 1
            if count >= BATCH_LIMIT:
                batch.commit()
                batch = self.db.batch()
                count = 0
        if count:
            batch.commit()
        self.written.extend(p for p, _ in items)


def get_firestore_client(service_account: str | None):
    """Mesma convenção de gravar_firestore.py: env, --service-account ou ADC."""
    import firebase_admin
    from firebase_admin import credentials, firestore
    if service_account:
        cred = credentials.Certificate(service_account)
    elif os.environ.get("FIREBASE_SERVICE_ACCOUNT_JSON"):
        info = json.loads(os.environ["FIREBASE_SERVICE_ACCOUNT_JSON"])
        cred = credentials.Certificate(info)
    else:
        cred = credentials.ApplicationDefault()
    try:
        app = firebase_admin.get_app("profeta-snapshots")
    except ValueError:
        app = firebase_admin.initialize_app(cred, name="profeta-snapshots")
    return firestore.client(app)


# ---------------------------------------------------------------------------
# Construtores de documentos (contrato §4.3 e §7.2)
# ---------------------------------------------------------------------------
def round_stats_path(season: int, edition_id: str, round_no: int) -> str:
    return f"seasons/{season}/round-stats/{edition_id}_{round_no}"


def team_state_path(season: int, edition_id: str, team_slug: str, round_no: int) -> str:
    return f"seasons/{season}/team-states/{edition_id}_{team_slug}_{round_no}"


def prediction_base_path(season: int, edition_id: str, match_id: str) -> str:
    return f"seasons/{season}/predictions/{edition_id}_{match_id}"


def processing_path(season: int, edition_id: str) -> str:
    return f"seasons/{season}/processing/{edition_id}"


def build_round_stats(season: int, edition_id: str, round_no: int, state: IncrementalState,
                      games: list[Match], prev_hash: str, input_hash: str,
                      consolidated_at: str) -> tuple[str, dict]:
    doc = {
        "competitionId": COMPETITION_ID,
        "season": season,
        "editionId": edition_id,
        "round": round_no,
        "status": "closed",
        "gamesApplied": [m.match_id for m in games],
        "gamesCount": len(games),
        "prevStateHash": prev_hash,
        "inputHash": input_hash,
        "stateHash": state.state_hash(),
        "motorVersion": MOTOR_VERSION,
        "pipelineVersion": PIPELINE_VERSION,
        "consolidatedAt": consolidated_at,
        "state": state.to_dict(),
    }
    return round_stats_path(season, edition_id, round_no), doc


def build_team_states(season: int, edition_id: str, round_no: int,
                      state: IncrementalState, consolidated_at: str) -> list[tuple[str, dict]]:
    out = []
    for key in sorted(state.team_names):
        ts = state.team_state(state.team_names[key])
        doc = {
            "competitionId": COMPETITION_ID,
            "season": season,
            "editionId": edition_id,
            "round": round_no,
            "cutoff": round_no,
            "teamId": slug_time(ts["team"]),
            "team": ts["team"],
            "elo": ts["elo"],
            "games": ts["games"],
            "points": ts["points"],
            "formLast5": ts["formLast5"],
            "formFactor": ts["formFactor"],
            "homeGames": ts["homeGames"],
            "awayGames": ts["awayGames"],
            "attackHome": ts["attackHome"],
            "defenceHome": ts["defenceHome"],
            "attackAway": ts["attackAway"],
            "defenceAway": ts["defenceAway"],
            "restDaysSinceLastMatch": ts["restDaysSinceLastMatch"],
            "lastMatchDate": ts["lastMatchDate"],
            "sampleSize": state.total,
            "motorVersion": MOTOR_VERSION,
            "consolidatedAt": consolidated_at,
        }
        out.append((team_state_path(season, edition_id, slug_time(ts["team"]), round_no), doc))
    return out


def build_prediction_docs(season: int, edition_id: str, state: IncrementalState,
                          target: Match, from_round: int,
                          generated_at: str) -> list[tuple[str, dict]]:
    """Versão PREVIEW_INITIAL + official/current de um jogo da próxima rodada."""
    pred = state.predict(target)
    if pred is None:
        return []  # sem histórico anterior: sem palpite (regra do Kotlin)
    version_id = f"r{from_round}-{state.state_hash()[:8]}"
    base = prediction_base_path(season, edition_id, target.match_id)
    probs = {"home": pred["elo"][0], "draw": pred["elo"][1], "away": pred["elo"][2]}
    version_doc = {
        "competitionId": COMPETITION_ID,
        "season": season,
        "editionId": edition_id,
        "matchId": target.match_id,
        "documentId": target.document_id,
        "home": target.home,
        "away": target.away,
        "round": target.round,
        "kickoff": target.kickoff,
        "status": "PREVIEW_INITIAL",
        "versionId": version_id,
        "probs": probs,
        "score": {"home": pred["score"][0], "away": pred["score"][1]},
        "expectedGoals": {"home": pred["xh"], "away": pred["xa"]},
        "poissonProbs": {"home": pred["poisson"][0], "draw": pred["poisson"][1],
                         "away": pred["poisson"][2]},
        "blendProbs": {"home": pred["blend"][0], "draw": pred["blend"][1],
                       "away": pred["blend"][2]},
        "targetOutcome": pred["target"],
        "modelVersion": MOTOR_VERSION,
        "dataVersion": state.state_hash(),
        "generatedFromRound": from_round,
        "generatedAt": generated_at,
    }
    official_doc = {
        "competitionId": COMPETITION_ID,
        "season": season,
        "editionId": edition_id,
        "matchId": target.match_id,
        "documentId": target.document_id,
        "currentVersion": version_id,
        "status": "PREVIEW_INITIAL",
        "frozenVersion": None,
        "frozenAt": None,
        "updatedAt": generated_at,
    }
    return [(f"{base}/versions/{version_id}", version_doc),
            (f"{base}/official/current", official_doc)]


# ---------------------------------------------------------------------------
# Consolidação
# ---------------------------------------------------------------------------
def input_hash_for(prev_hash: str, games: list[Match]) -> str:
    payload = {"prev": prev_hash,
               "games": sorted((m.match_id, m.hg, m.ag) for m in games)}
    return hashlib.sha256(json.dumps(payload, sort_keys=True).encode()).hexdigest()


def load_snapshot(store, season: int, edition_id: str, round_no: int):
    """Snapshot da rodada N. Rodada 0 = estado inicial (preseason): o snapshot
    final da temporada anterior, gravado como {editionId}_0 no bootstrap."""
    doc = store.get(round_stats_path(season, edition_id, round_no))
    if doc is None:
        return None
    return IncrementalState.from_dict(doc["state"])


def replay_rounds(matches_by_round: dict[int, list[Match]], state: IncrementalState,
                  from_round: int, to_round: int) -> IncrementalState:
    """Reaplica rodadas from_round..to_round ao estado (reprocessamento após
    correção; nunca recalcula a base inteira a partir do zero quando há
    snapshot anterior — mas o replay é a forma de reconstruir um snapshot
    ausente)."""
    for rnd in range(from_round, to_round + 1):
        for m in matches_by_round.get(rnd, []):
            if m.finished:
                state.apply(m)
    return state


def generate_next_round_predictions(store, season: int, edition_id: str,
                                    state: IncrementalState, target_round: int,
                                    matches_by_round: dict[int, list[Match]],
                                    from_round: int, now: datetime,
                                    generated_at: str, report: dict) -> int:
    """Gera PREVIEW_INITIAL para os jogos da rodada-alvo a partir do estado.

    Idempotente por jogo: se o official já aponta para a versão que este
    estado geraria, nada é reescrito (rerun após interrupção preenche só o
    que falta). Jogos já congelados (LOCKED_AT_KICKOFF) ou já iniciados
    nunca ganham nova versão.
    """
    generated = 0
    for target in matches_by_round.get(target_round, []):
        official_path = f"{prediction_base_path(season, edition_id, target.match_id)}/official/current"
        existing = store.get(official_path)
        if existing and existing.get("status") == "LOCKED_AT_KICKOFF":
            continue
        kickoff = kickoff_dt(target.date, target.kickoff[11:16] if target.kickoff else None)
        if kickoff <= now:
            continue  # jogo já iniciado: não gera previsão retroativa
        expected_version = f"r{from_round}-{state.state_hash()[:8]}"
        if existing and existing.get("currentVersion") == expected_version:
            continue  # já gerada a partir deste estado
        built = build_prediction_docs(season, edition_id, state, target,
                                      from_round, generated_at)
        if not built:
            report["predictionsSkippedNoHistory"] += 1
            continue
        store.put_many(built)
        generated += 1
    return generated


def consolidate_season(matches: list[Match], season: int, edition_id: str,
                       store, start_state: IncrementalState | None = None,
                       start_round: int = 1, end_round: int = RODADAS_POR_TEMPORADA,
                       now: datetime | None = None,
                       reprocess_from: int | None = None) -> dict:
    """Consolida rodadas start_round..end_round. Retorna relatório da execução.

    `now` é o instante de referência para o congelamento (padrão: agora).
    Em validação offline, `now` é simulado por rodada.
    """
    if not matches:
        # Temporada ainda sem nenhum jogo (não começou): nada a consolidar.
        # Não é erro — encerra com sucesso e sem escrever nada. O guarda da
        # rodada (len(games) != 10) continua sendo erro: com jogos na base,
        # uma rodada incompleta é base incompleta, não temporada vazia.
        return {"season": season, "editionId": edition_id,
                "status": "empty-season", "rounds": {},
                "predictionsGenerated": 0, "predictionsSkippedNoHistory": 0,
                "roundsSkippedIdentical": 0, "roundsOpen": [],
                "locksApplied": 0, "docsWritten": 0,
                "finalStateHash": IncrementalState().state_hash(),
                "finalApplied": 0, "lastConsolidatedRound": 0}
    now = now or datetime.now(timezone.utc)
    matches_by_round: dict[int, list[Match]] = {}
    for m in matches:
        matches_by_round.setdefault(m.round, []).append(m)
    for rnd in matches_by_round:
        matches_by_round[rnd].sort(key=lambda m: (m.date, m.home, m.away))

    proc_path = processing_path(season, edition_id)
    processing = store.get(proc_path) or {
        "competitionId": COMPETITION_ID, "season": season, "editionId": edition_id,
        "lastConsolidatedRound": 0, "lastStateHash": None, "rounds": {},
        "motorVersion": MOTOR_VERSION, "pipelineVersion": PIPELINE_VERSION,
    }
    # O documento de processamento pode já existir no formato do importador
    # (gravar_firestore.py: competitionId/season/editionId/importador/
    # totalJogos/rodadas/fontePrincipal/fonteValidacao/dataImportacao/
    # ultimaImportacao/importadoEm), sem as chaves do pipeline. Sem
    # normalizar aqui, o primeiro acesso a processing["rounds"] quebra com
    # KeyError no caminho live — foi o que derrubou a execução live de 2026
    # (run 47516635743). O dry-run não via porque o DryRunStore começa vazio
    # e cai no default acima. Preserva os campos do importador; só completa
    # as chaves do pipeline que faltam.
    for _chave, _padrao in (
            ("competitionId", COMPETITION_ID),
            ("season", season),
            ("editionId", edition_id),
            ("lastConsolidatedRound", 0),
            ("lastStateHash", None),
            ("rounds", {}),
            ("motorVersion", MOTOR_VERSION),
            ("pipelineVersion", PIPELINE_VERSION)):
        processing.setdefault(_chave, _padrao)

    if reprocess_from is not None:
        # Descarta o cursor a partir da rodada afetada; snapshots anteriores ficam.
        processing["lastConsolidatedRound"] = reprocess_from - 1
        processing["rounds"] = {k: v for k, v in processing["rounds"].items()
                                if int(k) < reprocess_from}
        start_round = reprocess_from

    # Estado inicial: snapshot da rodada anterior ao início. No reprocessamento,
    # o estado é SEMPRE o snapshot da rodada anterior à afetada (ou o replay
    # até ela) — nunca um estado final, que já conteria o resultado corrigido.
    state = start_state
    if reprocess_from is not None:
        state = load_snapshot(store, season, edition_id, reprocess_from - 1)
        if state is None:
            state = IncrementalState()
            replay_rounds(matches_by_round, state, 1, reprocess_from - 1)
    else:
        if state is None:
            state = load_snapshot(store, season, edition_id, start_round - 1)
        if state is None:
            state = IncrementalState()
            replay_rounds(matches_by_round, state, 1, start_round - 1)

    report = {"season": season, "editionId": edition_id, "rounds": {},
              "predictionsGenerated": 0, "predictionsSkippedNoHistory": 0,
              "roundsSkippedIdentical": 0, "roundsOpen": [], "locksApplied": 0,
              "docsWritten": 0}

    # Início de temporada: previsões da rodada 1 a partir do estado acumulado
    # da temporada anterior (snapshot da rodada 0 / preseason). Sem histórico
    # (temporada 2022), não há palpite — igual ao backtest (10 sem palpite).
    if start_round == 1 and state.total > 0:
        gen = generate_next_round_predictions(
            store, season, edition_id, state, 1, matches_by_round,
            0, now, utcnow_iso(), report)
        report["predictionsGenerated"] += gen
        report["docsWritten"] += 2 * gen

    for rnd in range(start_round, end_round + 1):
        games = matches_by_round.get(rnd, [])
        if len(games) != JOGOS_POR_RODADA:
            falhar(f"rodada {rnd} da temporada {season} tem {len(games)} jogos "
                   f"(esperado {JOGOS_POR_RODADA}) — base incompleta, consolidação abortada")
        finished = [m for m in games if m.finished]
        if len(finished) != JOGOS_POR_RODADA:
            # Rodada aberta (jogo adiado): não consolida e para aqui, porque
            # as rodadas seguintes dependem desta. Mas a próxima rodada ainda
            # precisa de previsões: gera do ÚLTIMO snapshot consolidado
            # (from_round = rnd - 1). Quando o jogo adiado for disputado e a
            # rodada fechar, os jogos ainda não iniciados ganham nova versão.
            report["roundsOpen"].append({"round": rnd, "finished": len(finished),
                                         "pending": [m.match_id for m in games if not m.finished]})
            gen = generate_next_round_predictions(
                store, season, edition_id, state, rnd + 1, matches_by_round,
                rnd - 1, now, utcnow_iso(), report)
            report["predictionsGenerated"] += gen
            report["docsWritten"] += 2 * gen
            break
        prev_hash = state.state_hash()
        ihash = input_hash_for(prev_hash, finished)
        recorded = processing["rounds"].get(str(rnd))
        if recorded and recorded.get("inputHash") == ihash:
            # Idempotência: mesma entrada, nada a regravar. Carrega o snapshot
            # registrado e preenche previsões que uma execução interrompida
            # possa ter deixado de gerar; segue para a próxima rodada.
            snap = load_snapshot(store, season, edition_id, rnd)
            if snap is not None:
                state = snap
            gen = generate_next_round_predictions(
                store, season, edition_id, state, rnd + 1, matches_by_round,
                rnd, now, utcnow_iso(), report)
            report["predictionsGenerated"] += gen
            report["docsWritten"] += 2 * gen
            report["roundsSkippedIdentical"] += 1
            report["rounds"][rnd] = {"status": "skipped-identical",
                                     "stateHash": recorded.get("stateHash")}
            processing["lastConsolidatedRound"] = max(processing["lastConsolidatedRound"], rnd)
            continue

        consolidated_at = utcnow_iso()
        for m in finished:
            state.apply(m)
        path, doc = build_round_stats(season, edition_id, rnd, state, finished,
                                      prev_hash, ihash, consolidated_at)
        docs = [(path, doc)]
        docs += build_team_states(season, edition_id, rnd, state, consolidated_at)
        store.put_many(docs)
        report["docsWritten"] += len(docs)

        # Previsões da próxima rodada, a partir do snapshot recém-consolidado.
        gen = generate_next_round_predictions(
            store, season, edition_id, state, rnd + 1, matches_by_round,
            rnd, now, consolidated_at, report)
        report["predictionsGenerated"] += gen
        report["docsWritten"] += 2 * gen

        processing["rounds"][str(rnd)] = {
            "status": "closed", "stateHash": state.state_hash(), "inputHash": ihash,
            "appliedMatchIds": [m.match_id for m in finished],
            "consolidatedAt": consolidated_at,
        }
        processing["lastConsolidatedRound"] = rnd
        processing["lastStateHash"] = state.state_hash()
        processing["updatedAt"] = consolidated_at
        report["rounds"][rnd] = {"status": "closed", "stateHash": state.state_hash(),
                                 "docs": len(docs) + 2 * gen}

    # Congelamento: previsões cujo apito já passou viram LOCKED_AT_KICKOFF.
    report["locksApplied"] = lock_due_predictions(
        store, matches, season, edition_id, now)

    processing["motorVersion"] = MOTOR_VERSION
    processing["pipelineVersion"] = PIPELINE_VERSION
    store.put(proc_path, processing)
    report["docsWritten"] += 1
    report["finalStateHash"] = state.state_hash()
    report["finalApplied"] = state.applied
    report["lastConsolidatedRound"] = processing["lastConsolidatedRound"]
    return report


def lock_due_predictions(store, matches: list[Match], season: int,
                         edition_id: str, now: datetime) -> int:
    """Congela previsões de jogos cujo início já passou. A versão congelada
    nunca é reescrita depois (contrato §7.2). Retorna quantas foram congeladas."""
    locked = 0
    for m in matches:
        if m.kickoff is None:
            continue
        kickoff = kickoff_dt(m.date, m.kickoff[11:16])
        if kickoff > now:
            continue
        base = prediction_base_path(season, edition_id, m.match_id)
        official = store.get(f"{base}/official/current")
        if not official or official.get("status") == "LOCKED_AT_KICKOFF":
            continue
        version = official["currentVersion"]
        official = dict(official)
        official["status"] = "LOCKED_AT_KICKOFF"
        official["frozenVersion"] = version
        official["frozenAt"] = utcnow_iso()
        official["updatedAt"] = official["frozenAt"]
        store.put(f"{base}/official/current", official)
        locked += 1
    return locked


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------
def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--season", type=int, required=True)
    ap.add_argument("--fonte", choices=["json", "firestore"], default="firestore")
    ap.add_argument("--arquivo", type=str, default=None,
                    help="JSON de jogos (obrigatório com --fonte json)")
    ap.add_argument("--edition-id", type=str, default=None)
    ap.add_argument("--end-round", type=int, default=RODADAS_POR_TEMPORADA)
    ap.add_argument("--reprocess-from", type=int, default=None,
                    help="reprocessar a partir desta rodada (correção de resultado)")
    ap.add_argument("--state-file", type=str, default=None,
                    help="snapshot JSON inicial (bootstrap entre temporadas)")
    ap.add_argument("--out-dir", type=str, default=None,
                    help="saída do dry-run (padrão: snapshots/out/<season>)")
    ap.add_argument("--live", action="store_true",
                    help="gravar de fato no Firestore (sem isso, é dry-run)")
    ap.add_argument("--service-account", type=str, default=None)
    ap.add_argument("--now", type=str, default=None,
                    help="instante de referência ISO para o congelamento (testes)")
    ap.add_argument("--write-preseason", action="store_true",
                    help="grava o snapshot da rodada 0 (estado inicial da temporada) "
                         "a partir de --state-file e sai (bootstrap entre temporadas)")
    args = ap.parse_args()

    season = args.season
    edition_id = args.edition_id or edition_id_for(season)
    if args.now:
        now = datetime.fromisoformat(args.now)
        if now.tzinfo is None:
            from datetime import timedelta
            now = now.replace(tzinfo=timezone(timedelta(hours=-3)))
    else:
        now = None

    if args.live:
        db = get_firestore_client(args.service_account)
        store = FirestoreStore(db)
    else:
        out_dir = Path(args.out_dir) if args.out_dir else (
            Path(__file__).resolve().parent / "out" / str(season))
        store = DryRunStore(out_dir)

    if args.write_preseason:
        # Bootstrap: o estado final da temporada anterior vira o snapshot da
        # rodada 0 desta temporada. O estado vem de --state-file (JSON com o
        # campo "state", gerado por um replay dry-run das temporadas anteriores).
        if not args.state_file:
            falhar("--write-preseason exige --state-file")
        state = IncrementalState.from_dict(
            json.loads(Path(args.state_file).read_text(encoding="utf-8"))["state"])
        path, doc = build_round_stats(
            season, edition_id, 0, state, [], None,
            input_hash_for("preseason", []), utcnow_iso())
        doc["status"] = "preseason"
        doc["gamesApplied"] = []
        doc["gamesCount"] = 0
        store.put(path, doc)
        print(json.dumps({"preseason": path, "stateHash": state.state_hash(),
                          "applied": state.applied, "live": args.live},
                         ensure_ascii=False, indent=2))
        return

    if args.fonte == "json":
        if not args.arquivo:
            falhar("--fonte json exige --arquivo")
        matches = load_matches_json(Path(args.arquivo))
    else:
        db = get_firestore_client(args.service_account)
        matches = load_matches_firestore(db, season)
    matches = [m for m in matches if m.season == season]
    if not matches:
        # Temporada ainda sem jogos (não começou): nada a consolidar. Não é
        # erro de leitura nem de credencial — o job encerra com sucesso
        # (exit 0) e sem escrever nada. Antes era falhar() aqui e o dry-run
        # do merge do PR #4 caiu com exit 1 (run 47427895459).
        print(f"Temporada {season} ainda sem jogos — nada a consolidar.")
        print(json.dumps({
            "season": season, "editionId": edition_id, "status": "empty-season",
            "rounds": {}, "predictionsGenerated": 0,
            "predictionsSkippedNoHistory": 0, "roundsSkippedIdentical": 0,
            "roundsOpen": [], "locksApplied": 0, "docsWritten": 0,
            "live": args.live,
        }, ensure_ascii=False, indent=2))
        return

    start_state = None
    if args.state_file:
        start_state = IncrementalState.from_dict(
            json.loads(Path(args.state_file).read_text(encoding="utf-8"))["state"])

    report = consolidate_season(
        matches, season, edition_id, store, start_state=start_state,
        end_round=args.end_round, now=now, reprocess_from=args.reprocess_from)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if not args.live:
        print(f"\nDry-run: documentos em {store.out_dir} "
              f"({len(store.written)} escritos nesta execução)")


if __name__ == "__main__":
    main()
