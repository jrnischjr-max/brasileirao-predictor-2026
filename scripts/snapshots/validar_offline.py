#!/usr/bin/env python3
"""Validação offline do pipeline de snapshots incrementais.

Compara as previsões geradas pelo pipeline (consolidar_snapshots.py, via
DryRunStore) com a referência do backtest (variante A, backtest.py), sobre a
mesma base local 2022-2026 (1.900 jogos). Testa ainda:

  1. equivalência das previsões (campo a campo, Elo/Poisson/blend/placar/xG);
  2. métricas 1X2 e placar exato do pipeline vs backtest;
  3. round-trip dos snapshots nos checkpoints R10/R19/R38 (hash estável,
     previsões da próxima rodada idênticas a partir do estado desserializado);
  4. idempotência (reexecutar a temporada 2024 inteira não muda nada);
  5. correção de resultado (virar um placar da R10 de 2024: snapshots R1-R9
     intactos, R10+ iguais a um replay do zero, previsões congeladas da R11
     preservadas, R12+ regeneradas a partir do estado corrigido);
  6. jogo adiado (rodada aberta: não consolida, gera previsões da próxima
     rodada a partir do último snapshot; ao disputar o jogo, consolida e
     regenera);
  7. congelamento no kickoff (ao fim, as 1.890 previsões estão LOCKED);
  8. custo e tamanho (aplicações ao estado, KB por snapshot/doc);
  9. temporada vazia: a CLI encerra com sucesso (exit 0) e sem escrever
     nada quando a temporada ainda não tem jogos (era o erro que derrubou
     o dry-run do merge do PR #4, run 47427895459).
 10. official/current no caminho live: o ponteiro da previsão vigente vive
     em `.../predictions/{doc}/official/current` (6 segmentos), não em
     `.../official` (5 segmentos, inválido — o `_ref` do FirestoreStore
     quebrava com IndexError na primeira escrita live, e a validação
     offline não via porque usa DryRunStore/arquivos). Regressão com um
     cliente falso do Admin SDK: put/get no caminho novo, rejeição do
     caminho antigo e uma mini-consolidação live simulada (2024, R1–R2)
     com o FirestoreStore, conferindo que todos os caminhos escritos têm
     nº par de segmentos e que os officials estão em `official/current`
     — o mesmo caminho que o app lê (PrevisoesProntas.kt).
 11. processing doc do importador no caminho live: o documento
     `seasons/{season}/processing/{editionId}` já existe no Firestore no
     formato do importador (gravar_firestore.py: importador/totalJogos/
     rodadas/fontes/datas — sem "rounds"/"lastConsolidatedRound"), e o
     `consolidate_season` lia `processing["rounds"]` direto, quebrando
     com KeyError na primeira execução live de 2026 (run 47516635743).
     O dry-run não via porque o DryRunStore começa vazio. Regressão com
     o cliente falso do Admin SDK: pré-popula o doc no formato exato do
     importador e roda uma mini-consolidação live (2026, R1) e um
     reprocessamento (reprocess_from=1), conferindo que não há KeyError,
     que o doc final ganha "rounds"/"lastConsolidatedRound" e que os
     campos do importador continuam intactos.

Não toca no Firestore nem na rede. O relógio (`now`) é simulado por rodada:
para consolidar a rodada R, now = 1 min antes do primeiro apito da rodada
R+1 (última rodada: 1 dia após o último apito), reproduzindo o instante em
que o job rodaria em produção.

Uso:
    python3 validar_offline.py [--out-dir validacao] [--keep]
Saída: resultados-validacao.json no out-dir + resumo impresso.
Código de saída 0 se todas as verificações passarem, 1 caso contrário.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
import time
from collections import defaultdict
from datetime import datetime, timedelta, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
BASE = HERE.parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(BASE / "backtest"))

import backtest as bt  # referência: variante A do backtest
import consolidar_snapshots as cs
from motor_incremental import IncrementalState, Match

SEASONS = (2022, 2023, 2024, 2025, 2026)
FILES = {
    2022: BASE / "importacao-2022" / "api-football-2022.json",
    2023: BASE / "importacao-2023-2026" / "api-football-2023.json",
    2024: BASE / "importacao-2023-2026" / "api-football-2024.json",
    2025: BASE / "importacao-2023-2026" / "openfootball-2025.json",
    2026: BASE / "importacao-2023-2026" / "openfootball-2026.json",
}
CHECKPOINT_ROUNDS = (10, 19, 38)
PRED_FIELDS = ("probs", "poissonProbs", "blendProbs", "score",
               "expectedGoals", "targetOutcome", "dataVersion",
               "generatedFromRound", "versionId")


# ---------------------------------------------------------------------------
# Utilidades
# ---------------------------------------------------------------------------
def kickoff(m: Match) -> datetime:
    return cs.kickoff_dt(m.date, m.kickoff[11:16] if m.kickoff else None)


def first_kickoff(games: list[Match]) -> datetime:
    return min(kickoff(m) for m in games)


def last_kickoff(games: list[Match]) -> datetime:
    return max(kickoff(m) for m in games)


def by_round(matches: list[Match]) -> dict[int, list[Match]]:
    d: dict[int, list[Match]] = defaultdict(list)
    for m in matches:
        d[m.round].append(m)
    for games in d.values():
        games.sort(key=lambda m: (m.date, m.home, m.away))
    return d


def now_for_round(matches_by_rnd: dict[int, list[Match]], rnd: int) -> datetime:
    """Instante simulado para consolidar a rodada `rnd`."""
    if rnd < 38:
        return first_kickoff(matches_by_rnd[rnd + 1]) - timedelta(minutes=1)
    return last_kickoff(matches_by_rnd[38]) + timedelta(days=1)


def write_preseason(store, season: int, prev_state: IncrementalState) -> None:
    """Snapshot da rodada 0 = estado final da temporada anterior (bootstrap)."""
    edition = cs.edition_id_for(season)
    path, doc = cs.build_round_stats(
        season, edition, 0, prev_state, [], None,
        cs.input_hash_for("preseason", []), cs.utcnow_iso())
    doc["status"] = "preseason"
    doc["gamesApplied"] = []
    doc["gamesCount"] = 0
    store.put(path, doc)


def drive_season(store, matches: list[Match], season: int,
                 prev_final_state: IncrementalState | None) -> dict:
    """Roda o pipeline para uma temporada inteira, com o relógio simulado.

    Retorna o relatório agregado das chamadas. O estado da temporada anterior
    entra como snapshot da rodada 0 (preseason).
    """
    edition = cs.edition_id_for(season)
    matches_by_rnd = by_round(matches)
    if prev_final_state is not None:
        write_preseason(store, season, prev_final_state)
    agg = {"predictionsGenerated": 0, "roundsSkippedIdentical": 0,
           "roundsOpen": [], "locksApplied": 0, "docsWritten": 0, "rounds": {}}
    # Início de temporada: previsões da rodada 1 a partir do estado acumulado.
    rep = cs.consolidate_season(
        matches, season, edition, store, start_round=1, end_round=0,
        now=first_kickoff(matches_by_rnd[1]) - timedelta(minutes=1))
    _merge(agg, rep)
    for rnd in range(1, 39):
        rep = cs.consolidate_season(
            matches, season, edition, store, start_round=rnd, end_round=rnd,
            now=now_for_round(matches_by_rnd, rnd))
        _merge(agg, rep)
    return agg


def _merge(agg: dict, rep: dict) -> None:
    for key in ("predictionsGenerated", "roundsSkippedIdentical",
                "locksApplied", "docsWritten"):
        agg[key] += rep[key]
    agg["roundsOpen"] += rep["roundsOpen"]
    agg["rounds"].update(rep["rounds"])


def load_current_predictions(out_dir: Path) -> dict[tuple, dict]:
    """Versão de previsão vigente de cada jogo (a apontada pelo official),
    por (season, round, home, away). Um jogo pode ter várias versões (ex.:
    após correção de resultado); a vigente é a do official."""
    preds = {}
    for f in (out_dir / "seasons").rglob("predictions/*/official/current.json"):
        off = json.loads(f.read_text(encoding="utf-8"))
        vfile = f.parent.parent / "versions" / f"{off['currentVersion']}.json"
        doc = json.loads(vfile.read_text(encoding="utf-8"))
        key = (doc["season"], doc["round"], doc["home"], doc["away"])
        assert key not in preds, f"duas previsões vigentes para {key}"
        preds[key] = doc
    return preds


def load_officials(out_dir: Path) -> dict[tuple, dict]:
    offs = {}
    for f in (out_dir / "seasons").rglob("predictions/*/official/current.json"):
        doc = json.loads(f.read_text(encoding="utf-8"))
        offs[doc["matchId"]] = doc
    return offs


def snapshot_hashes(store, season: int) -> dict[int, str]:
    edition = cs.edition_id_for(season)
    out = {}
    for rnd in range(0, 39):
        doc = store.get(cs.round_stats_path(season, edition, rnd))
        if doc is not None:
            out[rnd] = doc["stateHash"]
    return out


def pred_compare(a: dict, b: dict) -> float:
    """Maior diferença absoluta entre duas versões de previsão (campos numéricos)."""
    worst = 0.0
    for field in ("probs", "poissonProbs", "blendProbs"):
        for k in ("home", "draw", "away"):
            worst = max(worst, abs(a[field][k] - b[field][k]))
    for k in ("home", "away"):
        worst = max(worst, abs(a["expectedGoals"][k] - b["expectedGoals"][k]))
    if a["score"] != b["score"] or a["targetOutcome"] != b["targetOutcome"]:
        worst = max(worst, 1.0)
    return worst


def doc_size_stats(out_dir: Path, pattern: str) -> dict:
    files = list((out_dir / "seasons").rglob(pattern))
    sizes = sorted(f.stat().st_size for f in files)
    if not sizes:
        return {"n": 0, "totalKB": 0.0, "meanKB": 0.0, "maxKB": 0.0}
    return {"n": len(sizes), "totalKB": round(sum(sizes) / 1024, 1),
            "meanKB": round(sum(sizes) / len(sizes) / 1024, 2),
            "maxKB": round(sizes[-1] / 1024, 2)}


# ---------------------------------------------------------------------------
# Referência: variante A do backtest, em processo
# ---------------------------------------------------------------------------
def reference_variant_a() -> tuple[dict[tuple, dict], IncrementalState]:
    matches = bt.load_matches()
    assert len(matches) == 1900, len(matches)
    by_sr: dict[tuple, list] = defaultdict(list)
    for m in matches:
        by_sr[(m.season, m.round)].append(m)
    for games in by_sr.values():
        games.sort(key=lambda m: (m.date, m.home, m.away))
    state = bt.IncrementalState()
    recs: dict[tuple, dict] = {}
    for season in SEASONS:
        for rnd in range(1, 39):
            for m in by_sr[(season, rnd)]:
                pred = state.predict(m)
                if pred is not None:
                    recs[(season, rnd, m.home, m.away)] = {
                        "elo": pred["elo"], "poisson": pred["poisson"],
                        "blend": pred["blend"], "score": pred["score"],
                        "target": pred["target"], "xh": pred["xh"],
                        "xa": pred["xa"], "actual": m.outcome(),
                        "actual_score": (m.hg, m.ag)}
            for m in by_sr[(season, rnd)]:
                state.apply(m)
    return recs, state


# ---------------------------------------------------------------------------
# Cliente falso do Admin SDK (só o que FirestoreStore usa)
# ---------------------------------------------------------------------------
class _FakeSnapshot:
    def __init__(self, doc):
        self._doc = doc

    @property
    def exists(self):
        return self._doc is not None

    def to_dict(self):
        return dict(self._doc) if self._doc is not None else None


class _FakeDocRef:
    def __init__(self, root, path):
        self._root = root
        self._path = path

    def collection(self, name):
        return _FakeCollection(self._root, f"{self._path}/{name}")

    def set(self, doc, merge=False):
        self._root[self._path] = dict(doc)

    def get(self):
        return _FakeSnapshot(self._root.get(self._path))


class _FakeCollection:
    def __init__(self, root, path):
        self._root = root
        self._path = path

    def document(self, doc_id):
        return _FakeDocRef(self._root, f"{self._path}/{doc_id}")


class _FakeBatch:
    def __init__(self, root):
        self._root = root
        self._pending = []

    def set(self, ref, doc, merge=False):
        self._pending.append((ref, doc))

    def commit(self):
        for ref, doc in self._pending:
            ref.set(doc)
        self._pending = []


class _FakeFirestore:
    """Só collection/document/batch — o suficiente para FirestoreStore."""

    def __init__(self):
        self.docs = {}

    def collection(self, name):
        return _FakeCollection(self.docs, name)

    def batch(self):
        return _FakeBatch(self.docs)


# ---------------------------------------------------------------------------
# Testes
# ---------------------------------------------------------------------------
def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out-dir", type=Path, default=HERE / "validacao")
    ap.add_argument("--keep", action="store_true",
                    help="não apaga o out-dir de uma execução anterior")
    args = ap.parse_args()
    out_dir: Path = args.out_dir
    failures: list[str] = []
    results: dict = {"checks": {}}

    def check(name: str, ok: bool, detail: str = "") -> None:
        results["checks"][name] = {"ok": ok, "detail": detail}
        print(f"[{'OK ' if ok else 'FALHOU'}] {name}" + (f" — {detail}" if detail else ""))
        if not ok:
            failures.append(name)

    t0 = time.perf_counter()

    # -- Referência ----------------------------------------------------------
    ref, ref_final_state = reference_variant_a()
    check("referencia_variante_a", len(ref) == 1890,
          f"{len(ref)} previsões de referência (esperado 1.890; 10 sem palpite na R1/2022)")

    # -- Pipeline: temporadas 2022-2026 -------------------------------------
    if out_dir.exists() and not args.keep:
        import shutil
        shutil.rmtree(out_dir)
    store = cs.DryRunStore(out_dir)
    all_matches: dict[int, list[Match]] = {}
    prev_state = None
    drive_reports = {}
    for season in SEASONS:
        matches = cs.load_matches_json(FILES[season])
        assert len(matches) == 380, (season, len(matches))
        all_matches[season] = matches
        drive_reports[season] = drive_season(store, matches, season, prev_state)
        prev_state = cs.load_snapshot(store, season, cs.edition_id_for(season), 38)
    drive_seconds = round(time.perf_counter() - t0, 1)
    results["driveSeconds"] = drive_seconds
    total_docs = len(list((out_dir / "seasons").rglob("*.json")))
    check("pipeline_drive", all(drive_reports[s]["roundsOpen"] == [] for s in SEASONS)
          and all(drive_reports[s]["locksApplied"] >= 0 for s in SEASONS),
          f"{drive_seconds}s; {total_docs} docs; "
          f"previsões geradas: {sum(r['predictionsGenerated'] for r in drive_reports.values())}")

    preds = load_current_predictions(out_dir)
    officials = load_officials(out_dir)
    check("pipeline_gerou_1890", len(preds) == 1890 and len(officials) == 1890,
          f"{len(preds)} versões vigentes, {len(officials)} officials")

    # Tamanhos medidos aqui (antes dos testes de correção, que adicionam
    # versões novas ao store principal).
    size_stats = {
        "snapshot": doc_size_stats(out_dir, "round-stats/*.json"),
        "teamState": doc_size_stats(out_dir, "team-states/*.json"),
        "predictionVersion": doc_size_stats(out_dir, "predictions/*/versions/*.json"),
        "totalDocs": total_docs,
    }

    # -- 1. Equivalência campo a campo --------------------------------------
    worst = 0.0
    worst_key = None
    missing = []
    for key, r in ref.items():
        doc = preds.get(key)
        if doc is None:
            missing.append(key)
            continue
        d = max(
            max(abs(doc["probs"]["home"] - r["elo"][0]),
                abs(doc["probs"]["draw"] - r["elo"][1]),
                abs(doc["probs"]["away"] - r["elo"][2])),
            max(abs(doc["poissonProbs"]["home"] - r["poisson"][0]),
                abs(doc["poissonProbs"]["draw"] - r["poisson"][1]),
                abs(doc["poissonProbs"]["away"] - r["poisson"][2])),
            max(abs(doc["blendProbs"]["home"] - r["blend"][0]),
                abs(doc["blendProbs"]["draw"] - r["blend"][1]),
                abs(doc["blendProbs"]["away"] - r["blend"][2])),
            abs(doc["expectedGoals"]["home"] - r["xh"]),
            abs(doc["expectedGoals"]["away"] - r["xa"]),
            0.0 if (tuple(doc["score"].values()) == r["score"]
                    and doc["targetOutcome"] == r["target"]) else 1.0)
        if d > worst:
            worst, worst_key = d, key
    check("equivalencia_previsoes", not missing and worst == 0.0,
          f"maior diff = {worst} em {worst_key}; faltando: {len(missing)}")
    results["maxDiff"] = worst

    # -- 2. Métricas do pipeline --------------------------------------------
    hits = sum(1 for key, r in ref.items()
               if preds[key]["targetOutcome"] == r["actual"])
    exact = sum(1 for key, r in ref.items()
                if tuple(preds[key]["score"].values()) == r["actual_score"])
    backtest = json.loads((BASE / "backtest" / "resultados.json").read_text(encoding="utf-8"))
    va = backtest["variant_a"]
    exp_hits = round(va["elo"]["accuracy"] * len(ref))
    exp_exact = round(va["elo"]["exact_score_rate"] * len(ref))
    check("metricas_iguais_backtest",
          hits == exp_hits and exact == exp_exact,
          f"pipeline 1X2 {hits}/1890 ({hits / 1890:.1%}), placar {exact}/1890 "
          f"({exact / 1890:.1%}) — backtest {exp_hits}/1890 e {exp_exact}/1890")
    results["metrics"] = {"correct1x2": hits, "correctScore": exact,
                          "n": len(ref)}

    # -- 3. Round-trip dos snapshots nos checkpoints -------------------------
    rt_fail = []
    rt_checked = 0
    for season in SEASONS:
        edition = cs.edition_id_for(season)
        for rnd in CHECKPOINT_ROUNDS:
            doc = store.get(cs.round_stats_path(season, edition, rnd))
            assert doc is not None, (season, rnd)
            state = IncrementalState.from_dict(doc["state"])
            rt_checked += 1
            if state.state_hash() != doc["stateHash"]:
                rt_fail.append((season, rnd, "hash"))
            expected_applied = (season - 2022) * 380 + rnd * 10
            if state.applied != expected_applied:
                rt_fail.append((season, rnd, f"applied {state.applied} != {expected_applied}"))
            # previsões da próxima rodada a partir do estado desserializado
            if rnd < 38:
                nxt = by_round(all_matches[season])[rnd + 1]
                for m in nxt:
                    p = state.predict(m)
                    if p is None:
                        rt_fail.append((season, rnd, "predict None"))
                        continue
                    doc_p = preds.get((season, rnd + 1, m.home, m.away))
                    if doc_p is None:
                        rt_fail.append((season, rnd, f"sem previsão {m.home}x{m.away}"))
                        continue
                    d = max(abs(doc_p["probs"]["home"] - p["elo"][0]),
                            abs(doc_p["expectedGoals"]["home"] - p["xh"]))
                    if d != 0.0 or tuple(doc_p["score"].values()) != p["score"]:
                        rt_fail.append((season, rnd, f"diff {d}"))
    check("round_trip_checkpoints", not rt_fail,
          f"{rt_checked} checkpoints R10/R19/R38 conferidos; falhas: {rt_fail[:3]}")
    results["checkpointsChecked"] = rt_checked

    # -- 4. Idempotência: reexecutar 2024 inteira ----------------------------
    before_versions = {k: hashlib.sha256(
        json.dumps(v, sort_keys=True).encode()).hexdigest()
        for k, v in preds.items() if k[0] == 2024}
    before_hash = snapshot_hashes(store, 2024)[38]
    rep_idem = drive_season(store, all_matches[2024], 2024,
                            cs.load_snapshot(store, 2023, cs.edition_id_for(2023), 38))
    preds_after = load_current_predictions(out_dir)
    after_versions = {k: hashlib.sha256(
        json.dumps(v, sort_keys=True).encode()).hexdigest()
        for k, v in preds_after.items() if k[0] == 2024}
    after_hash = snapshot_hashes(store, 2024)[38]
    check("idempotencia_2024",
          rep_idem["roundsSkippedIdentical"] == 38
          and rep_idem["predictionsGenerated"] == 0
          and before_versions == after_versions
          and before_hash == after_hash,
          f"rodadas puladas idênticas: {rep_idem['roundsSkippedIdentical']}/38; "
          f"previsões regeneradas: {rep_idem['predictionsGenerated']}; "
          f"versões 2024 inalteradas: {before_versions == after_versions}; "
          f"hash R38: {before_hash == after_hash}")

    # -- 5. Correção de resultado (2024, R10) --------------------------------
    matches_2024 = all_matches[2024]
    by_rnd_2024 = by_round(matches_2024)
    target_game = by_rnd_2024[10][0]  # primeiro jogo da R10, ordem cronológica
    corrected = []
    for m in matches_2024:
        if m is target_game:
            corrected.append(Match(m.season, m.round, m.date, m.home, m.away,
                                   m.ag, m.hg, match_id=m.match_id,
                                   document_id=m.document_id, kickoff=m.kickoff,
                                   situacao=m.situacao))
        else:
            corrected.append(m)
    baseline_hashes = snapshot_hashes(store, 2024)
    baseline_preds_2024 = {k: v for k, v in preds.items() if k[0] == 2024}

    # 5a. replay do zero com o resultado corrigido (store limpo)
    out_c = out_dir / "correcao-replay"
    store_c = cs.DryRunStore(out_c)
    prev_2023 = cs.load_snapshot(store, 2023, cs.edition_id_for(2023), 38)
    drive_season(store_c, corrected, 2024, prev_2023)
    corr_hashes = snapshot_hashes(store_c, 2024)
    corr_preds = load_current_predictions(out_c)
    unchanged_before = all(baseline_hashes[r] == corr_hashes[r] for r in range(1, 10))
    changed_after = all(baseline_hashes[r] != corr_hashes[r] for r in range(10, 39))
    preds_le10_same = all(
        pred_compare(baseline_preds_2024[k], corr_preds[k]) == 0.0
        for k in baseline_preds_2024 if k[1] <= 10)
    r11_differs = any(
        pred_compare(baseline_preds_2024[k], corr_preds[k]) > 0.0
        for k in baseline_preds_2024 if k[1] == 11)
    check("correcao_replay_do_zero",
          unchanged_before and changed_after and preds_le10_same and r11_differs,
          f"jogo corrigido: {target_game.home} {target_game.hg}x{target_game.ag} "
          f"{target_game.away} → {target_game.ag}x{target_game.hg} "
          f"(R10, {target_game.date}); snapshots R1–R9 iguais: {unchanged_before}; "
          f"R10–R38 diferentes: {changed_after}; previsões até R10 iguais: "
          f"{preds_le10_same}; ao menos uma previsão da R11 mudou: {r11_differs}")

    # 5b. reprocessamento no meio da temporada (o cenário real de uma
    # correção: ela é descoberta depois da R10, antes da R12 começar).
    # Store D: temporada 2024 rodada só até a R11 (relógio em R11), com as
    # previsões da R11 já congeladas e as da R12 como PREVIEW_INITIAL.
    out_d = out_dir / "correcao-reprocesso"
    store_d = cs.DryRunStore(out_d)
    write_preseason(store_d, 2024, prev_2023)
    for rnd in range(1, 12):
        cs.consolidate_season(all_matches[2024], 2024, cs.edition_id_for(2024),
                              store_d, start_round=rnd, end_round=rnd,
                              now=now_for_round(by_rnd_2024, rnd))
    now_corr = first_kickoff(by_rnd_2024[12]) - timedelta(minutes=1)
    rep_corr = cs.consolidate_season(
        corrected, 2024, cs.edition_id_for(2024), store_d,
        reprocess_from=10, end_round=11, now=now_corr)
    # continua a temporada com os jogos corrigidos
    for rnd in range(12, 39):
        cs.consolidate_season(corrected, 2024, cs.edition_id_for(2024),
                              store_d, start_round=rnd, end_round=rnd,
                              now=now_for_round(by_rnd_2024, rnd))
    reproc_hashes = snapshot_hashes(store_d, 2024)
    reproc_preds = load_current_predictions(out_d)
    snap_eq = all(reproc_hashes[r] == corr_hashes[r] for r in range(10, 39))
    snap_kept = all(reproc_hashes[r] == baseline_hashes[r] for r in range(1, 10))
    r11_officials = load_officials(out_d)
    r11_frozen = all(
        r11_officials[m.match_id]["status"] == "LOCKED_AT_KICKOFF"
        and r11_officials[m.match_id]["frozenVersion"]
        == baseline_preds_2024[(2024, 11, m.home, m.away)]["versionId"]
        for m in by_rnd_2024[11])
    r12plus_eq = all(
        pred_compare(reproc_preds[k], corr_preds[k]) == 0.0
        for k in corr_preds if k[1] >= 12)
    check("correcao_reprocess_from",
          snap_eq and snap_kept and r11_frozen and r12plus_eq,
          f"snapshots R10–R38 == replay do zero: {snap_eq}; R1–R9 intactos: "
          f"{snap_kept}; R11 congelada preservada: {r11_frozen}; "
          f"previsões R12+ == replay: {r12plus_eq}")

    # -- 6. Jogo adiado (2024, R15) ------------------------------------------
    out_p = out_dir / "adiado"
    store_p = cs.DryRunStore(out_p)
    write_preseason(store_p, 2024, prev_2023)
    for rnd in range(1, 15):
        cs.consolidate_season(all_matches[2024], 2024, cs.edition_id_for(2024),
                              store_p, start_round=rnd, end_round=rnd,
                              now=now_for_round(by_rnd_2024, rnd))
    postponed = by_rnd_2024[15][0]  # primeiro jogo da R15 (apito antes da R16)
    open_matches = []
    for m in all_matches[2024]:
        if m is postponed:
            open_matches.append(Match(m.season, m.round, m.date, m.home, m.away,
                                      None, None, match_id=m.match_id,
                                      document_id=m.document_id,
                                      kickoff=m.kickoff, situacao="SCHEDULED"))
        else:
            open_matches.append(m)
    rep_open = cs.consolidate_season(
        open_matches, 2024, cs.edition_id_for(2024), store_p,
        start_round=15, end_round=15,
        now=first_kickoff(by_rnd_2024[16]) - timedelta(minutes=1))
    r15_doc_open = store_p.get(cs.round_stats_path(2024, cs.edition_id_for(2024), 15))
    preds_open = load_current_predictions(out_p)
    r16_from_14 = all(
        preds_open[(2024, 16, m.home, m.away)]["generatedFromRound"] == 14
        for m in by_rnd_2024[16])
    # o jogo é disputado depois; a rodada fecha e as previsões são regeneradas
    rep_close = cs.consolidate_season(
        all_matches[2024], 2024, cs.edition_id_for(2024), store_p,
        start_round=15, end_round=15,
        now=kickoff(postponed) + timedelta(hours=1))
    preds_closed = load_current_predictions(out_p)
    r16_from_15 = all(
        preds_closed[(2024, 16, m.home, m.away)]["generatedFromRound"] == 15
        for m in by_rnd_2024[16])
    r15_doc_closed = store_p.get(cs.round_stats_path(2024, cs.edition_id_for(2024), 15))
    check("jogo_adiado",
          [r["round"] for r in rep_open["roundsOpen"]] == [15]
          and r15_doc_open is None and r16_from_14
          and rep_close["rounds"].get(15, {}).get("status") == "closed"
          and r15_doc_closed is not None and r16_from_15,
          f"jogo adiado: {postponed.home} x {postponed.away} ({postponed.date}); "
          f"rodada aberta detectada; previsões da R16 geradas da R14 e depois "
          f"regeneradas da R15: {r16_from_14} → {r16_from_15}")

    # -- 7. Congelamento final ------------------------------------------------
    # Varredura final de segurança (o teste de correção roda em stores
    # separados e não toca o store principal, então o esperado é 0 aqui:
    # o drive principal já congelou as 1.890 previsões ao longo das rodadas).
    relocked = 0
    for season in SEASONS:
        relocked += cs.lock_due_predictions(
            store, all_matches[season], season, cs.edition_id_for(season),
            datetime(2027, 1, 1, tzinfo=timezone.utc))
    officials_final = load_officials(out_dir)
    locked = [o for o in officials_final.values()
              if o["status"] == "LOCKED_AT_KICKOFF"]
    frozen_ok = all(o["frozenVersion"] == o["currentVersion"] for o in locked)
    check("congelamento_final",
          len(officials_final) == 1890 and len(locked) == 1890 and frozen_ok,
          f"{len(locked)}/1890 previsões LOCKED_AT_KICKOFF, "
          f"frozenVersion == currentVersion: {frozen_ok} "
          f"(varredura final recongelou {relocked}; esperado 0)")

    # -- 8. Custo e tamanho ---------------------------------------------------
    final_state = cs.load_snapshot(store, 2026, cs.edition_id_for(2026), 38)
    stats_snap = size_stats["snapshot"]
    stats_team = size_stats["teamState"]
    stats_pred = size_stats["predictionVersion"]
    scans_b = backtest["variant_b"]["cost"]["history_scans"]
    results["cost"] = {
        "applied": final_state.applied,
        "historyScansVariantB": scans_b,
        "ratio": round(scans_b / final_state.applied, 1),
        "snapshot": stats_snap, "teamState": stats_team,
        "predictionVersion": stats_pred, "totalDocs": size_stats["totalDocs"],
        "driveSeconds": drive_seconds,
    }
    check("custo_e_tamanho",
          final_state.applied == 1900 and stats_snap["n"] == 194,
          f"aplicações ao estado: {final_state.applied} (vs {scans_b:,} varreduras "
          f"da variante B — {scans_b / final_state.applied:,.0f}× mais leve); "
          f"snapshots: {stats_snap['n']} docs (38 na 2022, sem preseason; "
          f"39 nas demais, rodada 0 inclusa), média {stats_snap['meanKB']} KB, "
          f"máx {stats_snap['maxKB']} KB; team-states total {stats_team['totalKB']} KB; "
          f"versão de previsão média {stats_pred['meanKB']} KB; "
          f"total de docs: {size_stats['totalDocs']}")

    # -- 9. Temporada vazia (ainda não começou) ------------------------------
    # A CLI deve encerrar com sucesso (exit 0) e sem escrever nada quando a
    # temporada não tem jogos — era o erro "nenhum jogo da temporada 2027
    # encontrado" que derrubou o dry-run do merge do PR #4 (run 47427895459).
    # Dois casos: arquivo JSON vazio e arquivo com jogos de outra temporada
    # (o filtro por temporada deixa a lista vazia do mesmo jeito).
    empty_dir = out_dir / "temporada-vazia"
    empty_json = empty_dir / "vazia-2027.json"
    empty_json.parent.mkdir(parents=True, exist_ok=True)
    empty_json.write_text(json.dumps({"jogos": []}, ensure_ascii=False),
                          encoding="utf-8")
    casos_vazios = [
        ("arquivo vazio", ["--season", "2027", "--fonte", "json",
                           "--arquivo", str(empty_json),
                           "--out-dir", str(empty_dir / "out-vazia")]),
        ("jogos de outra temporada", ["--season", "2027", "--fonte", "json",
                                      "--arquivo", str(FILES[2026]),
                                      "--out-dir", str(empty_dir / "out-outra")]),
    ]
    vazios_ok = True
    detalhes_vazio = []
    for nome, extra in casos_vazios:
        proc = subprocess.run(
            [sys.executable, str(HERE / "consolidar_snapshots.py")] + extra,
            capture_output=True, text=True)
        out_caso = empty_dir / ("out-vazia" if nome == "arquivo vazio"
                                else "out-outra")
        escritos = list(out_caso.rglob("*.json")) if out_caso.exists() else []
        ok_caso = (proc.returncode == 0 and "ainda sem jogos" in proc.stdout
                   and '"empty-season"' in proc.stdout and not escritos)
        vazios_ok = vazios_ok and ok_caso
        detalhes_vazio.append(f"{nome}: exit {proc.returncode}, "
                              f"escritos {len(escritos)}")
    check("temporada_vazia", vazios_ok, "; ".join(detalhes_vazio))

    # -- 10. official/current no caminho live (regressão) ---------------------
    # O ponteiro da previsão vigente vive em `.../official/current` (6
    # segmentos), o mesmo caminho que o app lê (PrevisoesProntas.kt). O
    # caminho antigo `.../official` (5 segmentos) não é um documento
    # Firestore válido: o `_ref` quebrava com IndexError na primeira
    # escrita/leitura live, e a validação offline não via porque usa
    # DryRunStore (arquivos). Regressão com um cliente falso do Admin SDK
    # + uma mini-consolidação live simulada (2024, R1–R2) via FirestoreStore.
    fake_db = _FakeFirestore()
    fake_store = cs.FirestoreStore(fake_db)
    base_teste = "seasons/2024/predictions/brasileirao-serie-a-2024_999"
    doc_teste = {"currentVersion": "r0-abcdef12", "status": "PREVIEW_INITIAL"}
    fake_store.put(f"{base_teste}/official/current", doc_teste)
    lido = fake_store.get(f"{base_teste}/official/current")
    put_get_ok = lido is not None and lido.get("currentVersion") == "r0-abcdef12"
    try:
        fake_store.get(f"{base_teste}/official")
        antigo_rejeitado = False
    except ValueError as exc:
        antigo_rejeitado = "ímpar" in str(exc)
    matches_2024 = all_matches[2024]
    by_rnd_2024 = by_round(matches_2024)
    # Dirigido rodada a rodada, como o job em produção (o `now` de cada
    # chamada é 1 min antes do primeiro apito da rodada seguinte).
    edition_2024 = cs.edition_id_for(2024)
    rep_mini1 = cs.consolidate_season(
        matches_2024, 2024, edition_2024, fake_store,
        start_round=1, end_round=1, now=now_for_round(by_rnd_2024, 1))
    rep_mini2 = cs.consolidate_season(
        matches_2024, 2024, edition_2024, fake_store,
        start_round=2, end_round=2, now=now_for_round(by_rnd_2024, 2))
    gen_mini = rep_mini1["predictionsGenerated"] + rep_mini2["predictionsGenerated"]
    locks_mini = rep_mini2["locksApplied"]
    # Locks esperados: só os jogos da R2 com apito <= now. A R2 de 2024 tem
    # um jogo adiado (Cuiabá x Vitória, 05/06/2024) cujo apito é DEPOIS do
    # primeiro apito da R3 — as rodadas se sobrepõem no calendário, então
    # ele ainda não está congelado aqui. É comportamento correto, não bug.
    now2 = now_for_round(by_rnd_2024, 2)
    locks_esperados = sum(1 for m in by_rnd_2024[2] if kickoff(m) <= now2)
    adiado = next(m for m in by_rnd_2024[2]
                  if m.home == "Cuiabá" and m.away == "Vitória")
    off_adiado = fake_db.docs.get(
        f"seasons/2024/predictions/brasileirao-serie-a-2024_"
        f"{adiado.match_id}/official/current")
    adiado_nao_congelado = (off_adiado is not None
                            and off_adiado.get("status") != "LOCKED_AT_KICKOFF")
    escritos_fake = fake_store.written
    impares = [p for p in escritos_fake if len(p.split("/")) % 2 != 0]
    # Caminhos distintos (o lock regrava officials já escritos).
    officials_mini = {p for p in escritos_fake if p.endswith("/official/current")}
    # O caminho que o app lê para um jogo da R2 (primeiro da rodada):
    jogo_r2 = by_rnd_2024[2][0]
    caminho_app = (f"seasons/2024/predictions/"
                   f"brasileirao-serie-a-2024_{jogo_r2.match_id}/official/current")
    caminho_app_ok = caminho_app in fake_db.docs
    # Cada official aponta para uma versão que existe no store falso:
    versoes_ok = all(
        fake_db.docs[p]["currentVersion"] is not None
        and (p.rsplit("/official/current", 1)[0]
             + f"/versions/{fake_db.docs[p]['currentVersion']}") in fake_db.docs
        for p in officials_mini if p != f"{base_teste}/official/current")
    check("official_current_live",
          put_get_ok and antigo_rejeitado and not impares
          and len(officials_mini) - 1 == gen_mini == 20
          and locks_mini == locks_esperados and adiado_nao_congelado
          and caminho_app_ok and versoes_ok,
          f"put/get official/current ok={put_get_ok}; caminho antigo "
          f"rejeitado={antigo_rejeitado}; caminhos ímpares escritos: "
          f"{len(impares)}; officials distintos em official/current: "
          f"{len(officials_mini) - 1} (previsões geradas: {gen_mini}); "
          f"locks aplicados: {locks_mini} (esperados: {locks_esperados} — "
          f"Cuiabá x Vitória, adiado para 05/06, ainda não congelado); "
          f"caminho do app existe={caminho_app_ok}; versions conferem="
          f"{versoes_ok}")

    # -- 11. processing doc do importador no caminho live (regressão) -------
    # O doc seasons/{season}/processing/{editionId} já existe no Firestore
    # no formato do importador (montar_processing em gravar_firestore.py),
    # sem as chaves do pipeline. O consolidate_season fazia
    # `processing = store.get(proc_path) or {default}` — o default só vale
    # quando o doc NÃO existe — e depois lia processing["rounds"] direto:
    # KeyError na primeira execução live de 2026 (run 47516635743), antes
    # de processar qualquer rodada. O dry-run passava porque o DryRunStore
    # começa vazio. Reproduz o formato exato do importador (os 9 campos de
    # montar_processing + importadoEm; os valores de fonte/data são os de
    # 2026, o que importa é o formato) e roda a mini-consolidação live.
    doc_importador = {
        "competitionId": "brasileirao-serie-a", "season": 2026,
        "editionId": "brasileirao-serie-a-2026",
        "importador": "gravar_firestore.py v1", "totalJogos": 380,
        "rodadas": 38, "fontePrincipal": "openfootball",
        "fonteValidacao": "ESPN", "dataImportacao": "2026-12-04",
        "ultimaImportacao": "2026-12-04T12:00:00+00:00",
        "importadoEm": "2026-12-04T12:00:00+00:00",
    }
    matches_2026 = all_matches[2026]
    by_rnd_2026 = by_round(matches_2026)
    edition_2026 = cs.edition_id_for(2026)
    proc_2026 = cs.processing_path(2026, edition_2026)
    now1 = now_for_round(by_rnd_2026, 1)
    esperadas_r2 = sum(1 for m in by_rnd_2026[2] if kickoff(m) > now1)

    def _roda_com_doc_importador(reprocess_from=None):
        """Mini-consolidação live (2026, R1) com o doc do importador já lá."""
        db = _FakeFirestore()
        store = cs.FirestoreStore(db)
        store.put(proc_2026, dict(doc_importador))
        rep = cs.consolidate_season(
            matches_2026, 2026, edition_2026, store,
            start_round=1, end_round=1, now=now1,
            reprocess_from=reprocess_from)
        return db, rep

    def _confere_proc(db, rep, rotulo):
        """O doc final ganhou as chaves do pipeline sem perder as do importador."""
        proc_final = db.docs.get(proc_2026)
        if proc_final is None:
            return False, f"{rotulo}: processing doc sumiu"
        rounds = proc_final.get("rounds")
        ok = (rep["rounds"].get(1, {}).get("status") == "closed"
              and proc_final.get("lastConsolidatedRound") == 1
              and isinstance(rounds, dict)
              and rounds.get("1", {}).get("status") == "closed"
              and rep["predictionsGenerated"] == esperadas_r2
              and rep["docsWritten"] == 21 + 2 * esperadas_r2 + 1
              and proc_final.get("importador") == "gravar_firestore.py v1"
              and proc_final.get("totalJogos") == 380
              and proc_final.get("rodadas") == 38
              and proc_final.get("fontePrincipal") == "openfootball")
        detalhe = (f"{rotulo}: rounds[1]={rounds.get('1', {}).get('status') if isinstance(rounds, dict) else None}; "
                   f"lastConsolidatedRound={proc_final.get('lastConsolidatedRound')}; "
                   f"previsões R2={rep['predictionsGenerated']} (esperadas {esperadas_r2}); "
                   f"docsWritten={rep['docsWritten']} (21/rodada + 2×previsões + 1 processing); "
                   f"importador intacto={proc_final.get('importador')}")
        return ok, detalhe

    try:
        db_normal, rep_normal = _roda_com_doc_importador()
        ok_normal, det_normal = _confere_proc(db_normal, rep_normal, "normal")
    except KeyError as exc:
        ok_normal, det_normal = False, f"normal: KeyError {exc} (o bug voltou)"
    try:
        db_reproc, rep_reproc = _roda_com_doc_importador(reprocess_from=1)
        ok_reproc, det_reproc = _confere_proc(db_reproc, rep_reproc, "reprocess_from=1")
    except KeyError as exc:
        ok_reproc, det_reproc = False, f"reprocess_from=1: KeyError {exc} (o bug voltou)"
    check("processing_doc_importador", ok_normal and ok_reproc,
          det_normal + "; " + det_reproc)

    # -- Saída ----------------------------------------------------------------
    results["failures"] = failures
    results["passed"] = not failures
    (out_dir / "resultados-validacao.json").write_text(
        json.dumps(results, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"\n{'PASSOU' if not failures else 'FALHOU'}: "
          f"{len(results['checks']) - len(failures)}/{len(results['checks'])} verificações "
          f"— resultados em {out_dir / 'resultados-validacao.json'}")
    return 0 if not failures else 1


if __name__ == "__main__":
    raise SystemExit(main())
