#!/usr/bin/env python3
"""Motor incremental do Profeta 2027 — núcleo estatístico + estado serializável.

Porte fiel de MotorPalpites.kt (branch develop/2027, lido via API do GitHub
em 2026-12-04), extraído de backtest/backtest.py (variante A, motor 2027) e
estendido com serialização do estado para persistência em Firestore.

Parâmetros oficiais (baseline, mantidos após a calibragem de 2026-12-04 —
ver backtest/calibracao-elo-2022-2026.md; calibrar NÃO melhorou o acerto):
  Elo inicial 1500, k=20, vantagem de mandante 65, taxa de empate suavizada
  (empates + 5,4) / (total + 20).

Regras que este módulo preserva, exatamente como no Kotlin/backtest:
  - 1X2 oficial = Elo; o placar vem do Poisson contextual, condicionado ao
    resultado apontado pelo Elo (desempate favorece CASA, depois EMPATE).
  - Dixon-Coles NÃO entra: existe no Kotlin mas nunca é chamado no caminho
    oficial (código morto). O Poisson puro entra só como modelo de comparação.
  - Corte por RODADA: previsões da rodada R usam o snapshot consolidado ao
    fim da rodada R-1. Jogos adiados entram no snapshot da sua rodada.
  - Elo atravessa temporadas (replay cronológico 2022 -> 2026); time sem
    histórico começa em 1500; rebaixado mantém o rating congelado.

O estado (IncrementalState) é tudo que um snapshot por rodada precisa
guardar para reproduzir as previsões sem recomputar o histórico. Ele é
serializável em JSON (to_dict/from_dict) e tem hash canônico (state_hash)
para idempotência: consolidar a rodada R é função pura de (snapshot R-1,
jogos da rodada R) — reaplicar não duplica o efeito.

Nenhuma chave, token ou credencial neste arquivo. Nenhuma escrita no
Firestore aqui: a persistência vive em consolidar_snapshots.py.
"""
from __future__ import annotations

import hashlib
import json
import math
from collections import defaultdict, deque

MOTOR_VERSION = "motor_incremental v1 (Elo k=20, mando 65, empate 0.27/20; Poisson contextual)"

K_FACTOR = 20.0
HOME_ADV = 65.0
DRAW_PRIOR_NUM = 5.4      # 0.27 * 20, igual ao Kotlin (empates + 5.4)
DRAW_PRIOR_DEN = 20.0
EPS_LOGLOSS = 1e-6


class Match:
    __slots__ = ("season", "round", "date", "home", "away", "hg", "ag",
                 "match_id", "document_id", "kickoff", "situacao")

    def __init__(self, season, round_, date, home, away, hg, ag,
                 match_id=None, document_id=None, kickoff=None, situacao="FINISHED"):
        self.season = season
        self.round = round_
        self.date = date
        self.home = home
        self.away = away
        self.hg = hg
        self.ag = ag
        self.match_id = match_id
        self.document_id = document_id
        self.kickoff = kickoff
        self.situacao = situacao

    def outcome(self) -> int:
        return 0 if self.hg > self.ag else 1 if self.hg == self.ag else 2

    @property
    def finished(self) -> bool:
        return self.situacao == "FINISHED"


# ---------------------------------------------------------------------------
# Núcleo do motor — porte fiel de MotorPalpites.kt (via backtest.py)
# ---------------------------------------------------------------------------
def poisson(mean: float, goals: int) -> float:
    value = math.exp(-mean)
    for i in range(1, goals + 1):
        value *= mean / i
    return value


def elo_probs_from_ratings(rh: float, ra: float, draws: int, total: int):
    """Probabilidades 1X2 do Elo, exatamente como probabilidadesEloHistorico."""
    diff = rh + HOME_ADV - ra
    expected_home = 1.0 / (1.0 + math.exp(-math.log(10.0) * diff / 400.0))
    draw_rate = (draws + DRAW_PRIOR_NUM) / (total + DRAW_PRIOR_DEN) if total > 0 else 0.27
    decisive = min(1.0, max(0.0, (expected_home - draw_rate / 2.0) / (1.0 - draw_rate)))
    return ((1.0 - draw_rate) * decisive, draw_rate, (1.0 - draw_rate) * (1.0 - decisive))


def elo_step(ratings: dict, match: Match) -> None:
    h, a = match.home.casefold(), match.away.casefold()
    rh, ra = ratings.get(h, 1500.0), ratings.get(a, 1500.0)
    diff = rh + HOME_ADV - ra
    expected = 1.0 / (1.0 + math.exp(-math.log(10.0) * diff / 400.0))
    actual = 1.0 if match.hg > match.ag else 0.5 if match.hg == match.ag else 0.0
    change = K_FACTOR * (actual - expected)
    ratings[h], ratings[a] = rh + change, ra - change


def build_elo(history: list[Match]):
    """Reconstrói o Elo do zero sobre `history` (ordem cronológica)."""
    ratings: dict[str, float] = {}
    draws = 0
    for m in history:
        elo_step(ratings, m)
        draws += int(m.hg == m.ag)
    return ratings, draws, len(history)


def team_stats(history: list[Match]):
    stats: dict[str, list] = {}
    for m in history:
        h = stats.setdefault(m.home.casefold(), [m.home, 0, 0])
        a = stats.setdefault(m.away.casefold(), [m.away, 0, 0])
        h[1] += 1
        a[1] += 1
        if m.hg > m.ag:
            h[2] += 3
        elif m.hg < m.ag:
            a[2] += 3
        else:
            h[2] += 1
            a[2] += 1
    return stats


def recent_form_factor(name: str, history: list[Match], stats) -> tuple[float, str]:
    """formaRecente() do Kotlin. Retorna (fator, string V/E/D mais recente primeiro)."""
    recent = [m for m in history
              if m.home.casefold() == name.casefold() or m.away.casefold() == name.casefold()][-5:][::-1]
    if not recent:
        return 1.0, "Sem histórico"
    averages = [v[2] / v[1] for v in stats.values() if v[1] > 0]
    league_ppg = sum(averages) / len(averages) if averages else 1.5
    weighted_points = weight_total = goal_diff = 0.0
    form = []
    for index, m in enumerate(recent):
        weight = float(5 - index)
        at_home = m.home.casefold() == name.casefold()
        scored, conceded = (m.hg, m.ag) if at_home else (m.ag, m.hg)
        points = 3.0 if scored > conceded else 1.0 if scored == conceded else 0.0
        opponent = m.away if at_home else m.home
        opp = stats.get(opponent.casefold())
        opp_ppg = (opp[2] / opp[1]) if opp and opp[1] > 0 else league_ppg
        adj = min(1.15, max(0.85, 0.85 + 0.15 * opp_ppg / league_ppg))
        weighted_points += points * adj * weight
        weight_total += weight
        goal_diff += scored - conceded
        form.append("V" if points == 3.0 else "E" if points == 1.0 else "D")
    avg_points = weighted_points / weight_total
    avg_gd = goal_diff / len(recent)
    factor = min(1.15, max(0.85, 1.0 + (avg_points - 1.5) * 0.07 + avg_gd * 0.035))
    return factor, "".join(form)


def h2h_factor(home: str, away: str, history: list[Match]) -> float:
    """fatorConfrontoDireto() do Kotlin: últimos 10 confrontos, peso crescente."""
    meetings = [m for m in history if
                (m.home.casefold() == home.casefold() and m.away.casefold() == away.casefold())
                or (m.home.casefold() == away.casefold() and m.away.casefold() == home.casefold())][-10:]
    if not meetings:
        return 1.0
    weighted = total_weight = 0.0
    for index, m in enumerate(meetings):
        weight = float(index + 1)
        home_was_home = m.home.casefold() == home.casefold()
        hg, ag = (m.hg, m.ag) if home_was_home else (m.ag, m.hg)
        result = 1.0 if hg > ag else -1.0 if hg < ag else 0.0
        weighted += result * weight
        total_weight += weight
    balance = weighted / total_weight if total_weight else 0.0
    return min(1.035, max(0.965, 1.0 + balance * 0.035))


def weighted_goals(games: list[Match], name: str, scored: bool) -> float:
    """golsPorJogo() do Kotlin: últimos 8 jogos, peso (indice+1), mais recente pesa mais."""
    recent = games[-8:]
    if not recent:
        return 0.0
    wsum = wtot = 0.0
    for index, m in enumerate(recent):
        at_home = m.home.casefold() == name.casefold()
        goals = (m.hg if scored else m.ag) if at_home else (m.ag if scored else m.hg)
        weight = float(index + 1)
        wsum += goals * weight
        wtot += weight
    return wsum / wtot if wtot else 0.0


def smooth(observed: float, reference: float, count: int) -> float:
    reliability = count / (count + 4.0)
    return reference + (observed - reference) * reliability


def expected_goals(home: str, away: str, history: list[Match]):
    """Gols esperados do Kotlin (Poisson contextual: ataque/defesa, forma, H2H)."""
    league_home = (sum(m.hg for m in history) / len(history)) if history else 1.35
    league_away = (sum(m.ag for m in history) / len(history)) if history else 1.10
    home_games = [m for m in history if m.home.casefold() == home.casefold()]
    away_games = [m for m in history if m.away.casefold() == away.casefold()]
    home_attack = smooth(weighted_goals(home_games, home, True) if home_games else league_home,
                         league_home, len(home_games))
    home_defence = smooth(weighted_goals(home_games, home, False) if home_games else league_away,
                          league_away, len(home_games))
    away_attack = smooth(weighted_goals(away_games, away, True) if away_games else league_away,
                         league_away, len(away_games))
    away_defence = smooth(weighted_goals(away_games, away, False) if away_games else league_home,
                          league_home, len(away_games))
    attack_home = min(2.5, max(0.35, home_attack / league_home))
    defence_away = min(2.5, max(0.35, away_defence / league_home))
    attack_away = min(2.5, max(0.35, away_attack / league_away))
    defence_home = min(2.5, max(0.35, home_defence / league_away))
    stats = team_stats(history)
    home_form, _ = recent_form_factor(home, history, stats)
    away_form, _ = recent_form_factor(away, history, stats)
    h2h = h2h_factor(home, away, history)
    xh = min(3.8, max(0.15, league_home * math.sqrt(attack_home * defence_away) * home_form * h2h))
    xa = min(3.8, max(0.15, league_away * math.sqrt(attack_away * defence_home) * away_form * (2.0 - h2h)))
    return xh, xa


def target_outcome(probs) -> int:
    """Regra do Kotlin: desempate favorece CASA, depois EMPATE."""
    if probs[0] >= probs[1] and probs[0] >= probs[2]:
        return 0
    if probs[1] >= probs[2]:
        return 1
    return 2


def best_score_matching_outcome(xh: float, xa: float, target: int):
    """Placar mais provável de Poisson dentro do resultado-alvo (Kotlin exato:
    itera gCasa 0..8, gFora 0..8; só troca o melhor com chance ESTRITAMENTE maior)."""
    best_chance = -1.0
    best = (0, 0)
    for gh in range(9):
        for ga in range(9):
            outcome = 0 if gh > ga else 1 if gh == ga else 2
            if outcome != target:
                continue
            chance = poisson(xh, gh) * poisson(xa, ga)
            if chance > best_chance:
                best_chance = chance
                best = (gh, ga)
    return best


def poisson_probs(xh: float, xa: float):
    """1X2 puro de Poisson (0..10 gols), como no laboratório — modelo de comparação."""
    home = draw = away = 0.0
    for gh in range(11):
        for ga in range(11):
            chance = poisson(xh, gh) * poisson(xa, ga)
            if gh > ga:
                home += chance
            elif gh == ga:
                draw += chance
            else:
                away += chance
    total = home + draw + away
    return (home / total, draw / total, away / total)


def predict_from_history(match: Match, history: list[Match]):
    """Caminho from-scratch (referência de equivalência). history = jogos
    finalizados anteriores ao corte. Retorna None sem histórico."""
    if not history:
        return None
    ratings, draws, total = build_elo(history)
    elo = elo_probs_from_ratings(
        ratings.get(match.home.casefold(), 1500.0),
        ratings.get(match.away.casefold(), 1500.0), draws, total)
    xh, xa = expected_goals(match.home, match.away, history)
    target = target_outcome(elo)
    score = best_score_matching_outcome(xh, xa, target)
    pois = poisson_probs(xh, xa)
    blend = tuple((a + b) / 2 for a, b in zip(elo, pois))
    return {"elo": elo, "poisson": pois, "blend": blend,
            "target": target, "score": score,
            "score_poisson": (math.floor(xh + 0.5), math.floor(xa + 0.5)),
            "score_blend": best_score_matching_outcome(xh, xa, target_outcome(blend)),
            "xh": xh, "xa": xa}


# ---------------------------------------------------------------------------
# Estado incremental (motor 2027) — serializável
# ---------------------------------------------------------------------------
class IncrementalState:
    """Tudo que o snapshot por rodada precisa guardar. Nada além disso é
    necessário para reproduzir as previsões do motor sem recomputar o histórico.

    Serialização (to_dict/from_dict): JSON puro, chaves ordenadas no hash.
    As filas (deque com maxlen) são salvas como listas em ordem cronológica
    (mais antigo primeiro); ao restaurar, o maxlen descarta o excedente —
    exatamente como o estado ao vivo faria.
    """

    def __init__(self):
        self.ratings: dict[str, float] = {}
        self.team_names: dict[str, str] = {}  # casefold -> nome canônico de exibição
        self.draws = 0
        self.total = 0
        self.league_hg = 0
        self.league_ag = 0
        self.league_n = 0
        self.team_games: dict[str, int] = defaultdict(int)
        self.team_points: dict[str, int] = defaultdict(int)
        self.last5: dict[str, deque] = defaultdict(lambda: deque(maxlen=5))
        self.last8_home: dict[str, deque] = defaultdict(lambda: deque(maxlen=8))
        self.last8_away: dict[str, deque] = defaultdict(lambda: deque(maxlen=8))
        self.h2h: dict[tuple, deque] = defaultdict(lambda: deque(maxlen=10))
        self.applied = 0  # jogos aplicados ao estado (custo do modo incremental)
        self._venue_counts: dict[str, list] = {}  # time -> [jogos em casa, jogos fora]
        self.last_date: str | None = None  # data do último jogo aplicado

    def apply(self, m: Match) -> None:
        elo_step(self.ratings, m)
        self.draws += int(m.hg == m.ag)
        self.total += 1
        self.league_hg += m.hg
        self.league_ag += m.ag
        self.league_n += 1
        for team, gf, ga, is_home, opp in (
                (m.home, m.hg, m.ag, True, m.away),
                (m.away, m.ag, m.hg, False, m.home)):
            key = team.casefold()
            self.team_names.setdefault(key, team)
            self.team_games[key] += 1
            self.team_points[key] += 3 if gf > ga else 1 if gf == ga else 0
            self.last5[key].append((m.date, opp, gf, ga, is_home))
            (self.last8_home if is_home else self.last8_away)[key].append((m.date, gf, ga))
        pair = tuple(sorted((m.home.casefold(), m.away.casefold())))
        self.h2h[pair].append((m.date, m.home, m.hg, m.ag))
        self.applied += 1
        hk, ak = m.home.casefold(), m.away.casefold()
        self._venue_counts.setdefault(hk, [0, 0])[0] += 1
        self._venue_counts.setdefault(ak, [0, 0])[1] += 1
        if self.last_date is None or m.date >= self.last_date:
            self.last_date = m.date

    # -- leituras do estado (mesmas fórmulas do Kotlin, sem varrer o histórico) --
    def _stats_view(self):
        return {k: [k, v, self.team_points[k]] for k, v in self.team_games.items()}

    def _form_factor(self, name: str):
        recent = list(self.last5[name.casefold()])[::-1]  # mais recente primeiro
        if not recent:
            return 1.0, "Sem histórico"
        stats = self._stats_view()
        averages = [v[2] / v[1] for v in stats.values() if v[1] > 0]
        league_ppg = sum(averages) / len(averages) if averages else 1.5
        weighted_points = weight_total = goal_diff = 0.0
        form = []
        for index, (date, opp, scored, conceded, at_home) in enumerate(recent):
            weight = float(5 - index)
            points = 3.0 if scored > conceded else 1.0 if scored == conceded else 0.0
            o = stats.get(opp.casefold())
            opp_ppg = (o[2] / o[1]) if o and o[1] > 0 else league_ppg
            adj = min(1.15, max(0.85, 0.85 + 0.15 * opp_ppg / league_ppg))
            weighted_points += points * adj * weight
            weight_total += weight
            goal_diff += scored - conceded
            form.append("V" if points == 3.0 else "E" if points == 1.0 else "D")
        avg_points = weighted_points / weight_total
        avg_gd = goal_diff / len(recent)
        return min(1.15, max(0.85, 1.0 + (avg_points - 1.5) * 0.07 + avg_gd * 0.035)), "".join(form)

    def _h2h_factor(self, home: str, away: str) -> float:
        pair = tuple(sorted((home.casefold(), away.casefold())))
        meetings = list(self.h2h.get(pair, []))
        if not meetings:
            return 1.0
        weighted = total_weight = 0.0
        for index, (date, hm, hg, ag) in enumerate(meetings):
            weight = float(index + 1)
            home_was_home = hm.casefold() == home.casefold()
            h_goals, a_goals = (hg, ag) if home_was_home else (ag, hg)
            result = 1.0 if h_goals > a_goals else -1.0 if h_goals < a_goals else 0.0
            weighted += result * weight
            total_weight += weight
        balance = weighted / total_weight if total_weight else 0.0
        return min(1.035, max(0.965, 1.0 + balance * 0.035))

    @staticmethod
    def _weighted_goals(deq, scored: bool) -> float:
        items = list(deq)
        if not items:
            return 0.0
        wsum = wtot = 0.0
        for index, (date, gf, ga) in enumerate(items):
            goals = gf if scored else ga
            weight = float(index + 1)
            wsum += goals * weight
            wtot += weight
        return wsum / wtot if wtot else 0.0

    def _expected_goals(self, home: str, away: str):
        league_home = (self.league_hg / self.league_n) if self.league_n else 1.35
        league_away = (self.league_ag / self.league_n) if self.league_n else 1.10
        hk, ak = home.casefold(), away.casefold()
        home_games_n = self._venue_counts.get(hk, (0, 0))[0]
        away_games_n = self._venue_counts.get(ak, (0, 0))[1]
        home_attack = smooth(
            self._weighted_goals(self.last8_home[hk], True) if self.last8_home[hk] else league_home,
            league_home, home_games_n)
        home_defence = smooth(
            self._weighted_goals(self.last8_home[hk], False) if self.last8_home[hk] else league_away,
            league_away, home_games_n)
        away_attack = smooth(
            self._weighted_goals(self.last8_away[ak], True) if self.last8_away[ak] else league_away,
            league_away, away_games_n)
        away_defence = smooth(
            self._weighted_goals(self.last8_away[ak], False) if self.last8_away[ak] else league_home,
            league_home, away_games_n)
        attack_home = min(2.5, max(0.35, home_attack / league_home))
        defence_away = min(2.5, max(0.35, away_defence / league_home))
        attack_away = min(2.5, max(0.35, away_attack / league_away))
        defence_home = min(2.5, max(0.35, home_defence / league_away))
        home_form, _ = self._form_factor(home)
        away_form, _ = self._form_factor(away)
        h2h = self._h2h_factor(home, away)
        xh = min(3.8, max(0.15, league_home * math.sqrt(attack_home * defence_away) * home_form * h2h))
        xa = min(3.8, max(0.15, league_away * math.sqrt(attack_away * defence_home) * away_form * (2.0 - h2h)))
        return xh, xa

    def predict(self, match: Match):
        """Previsão lida do estado, sem varrer o histórico. None sem histórico."""
        if self.total == 0:
            return None
        elo = elo_probs_from_ratings(
            self.ratings.get(match.home.casefold(), 1500.0),
            self.ratings.get(match.away.casefold(), 1500.0), self.draws, self.total)
        xh, xa = self._expected_goals(match.home, match.away)
        target = target_outcome(elo)
        score = best_score_matching_outcome(xh, xa, target)
        pois = poisson_probs(xh, xa)
        blend = tuple((a + b) / 2 for a, b in zip(elo, pois))
        return {"elo": elo, "poisson": pois, "blend": blend,
                "target": target, "score": score,
                "score_poisson": (math.floor(xh + 0.5), math.floor(xa + 0.5)),
                "score_blend": best_score_matching_outcome(xh, xa, target_outcome(blend)),
                "xh": xh, "xa": xa}

    # -- serialização (Firestore / JSON) --
    def to_dict(self) -> dict:
        return {
            "motorVersion": MOTOR_VERSION,
            "ratings": dict(sorted(self.ratings.items())),
            "teamNames": dict(sorted(self.team_names.items())),
            "draws": self.draws,
            "total": self.total,
            "leagueHg": self.league_hg,
            "leagueAg": self.league_ag,
            "leagueN": self.league_n,
            "teamGames": dict(sorted(self.team_games.items())),
            "teamPoints": dict(sorted(self.team_points.items())),
            "last5": {k: [list(t) for t in v] for k, v in sorted(self.last5.items())},
            "last8Home": {k: [list(t) for t in v] for k, v in sorted(self.last8_home.items())},
            "last8Away": {k: [list(t) for t in v] for k, v in sorted(self.last8_away.items())},
            "h2h": {"|".join(k): [list(t) for t in v] for k, v in sorted(self.h2h.items())},
            "applied": self.applied,
            "venueCounts": {k: list(v) for k, v in sorted(self._venue_counts.items())},
            "lastDate": self.last_date,
        }

    @classmethod
    def from_dict(cls, d: dict) -> "IncrementalState":
        st = cls()
        st.ratings = dict(d.get("ratings", {}))
        st.team_names = dict(d.get("teamNames", {}))
        st.draws = d.get("draws", 0)
        st.total = d.get("total", 0)
        st.league_hg = d.get("leagueHg", 0)
        st.league_ag = d.get("leagueAg", 0)
        st.league_n = d.get("leagueN", 0)
        st.team_games = defaultdict(int, d.get("teamGames", {}))
        st.team_points = defaultdict(int, d.get("teamPoints", {}))
        st.last5 = defaultdict(lambda: deque(maxlen=5),
                               {k: deque((tuple(t) for t in v), maxlen=5)
                                for k, v in d.get("last5", {}).items()})
        st.last8_home = defaultdict(lambda: deque(maxlen=8),
                                    {k: deque((tuple(t) for t in v), maxlen=8)
                                     for k, v in d.get("last8Home", {}).items()})
        st.last8_away = defaultdict(lambda: deque(maxlen=8),
                                    {k: deque((tuple(t) for t in v), maxlen=8)
                                     for k, v in d.get("last8Away", {}).items()})
        st.h2h = defaultdict(lambda: deque(maxlen=10),
                             {tuple(k.split("|")): deque((tuple(t) for t in v), maxlen=10)
                              for k, v in d.get("h2h", {}).items()})
        st.applied = d.get("applied", 0)
        st._venue_counts = {k: list(v) for k, v in d.get("venueCounts", {}).items()}
        st.last_date = d.get("lastDate")
        return st

    def state_hash(self) -> str:
        """Hash canônico do estado — idempotência e verificação de reprocessamento."""
        canonical = json.dumps(self.to_dict(), ensure_ascii=False, sort_keys=True)
        return hashlib.sha256(canonical.encode("utf-8")).hexdigest()

    # -- projeção por time (team-states) --
    def team_state(self, name: str) -> dict:
        """Estado de um time no corte atual: o que o contrato §4.3 pede em
        team-states, derivado do mesmo estado em memória (sem divergência
        com o round-stats). Descanso = dias desde o último jogo do time até
        a data do último jogo aplicado (informativo; o motor não usa)."""
        key = name.casefold()
        form_factor, form_str = self._form_factor(name)
        home_n, away_n = self._venue_counts.get(key, [0, 0])
        last_game_date = None
        if self.last5.get(key):
            last_game_date = list(self.last5[key])[-1][0]
        rest_days = None
        if last_game_date and self.last_date:
            from datetime import date as _date
            y1, m1, d1 = map(int, last_game_date.split("-"))
            y2, m2, d2 = map(int, self.last_date.split("-"))
            rest_days = (_date(y2, m2, d2) - _date(y1, m1, d1)).days
        return {
            "team": self.team_names.get(key, name),
            "teamKey": key,
            "elo": self.ratings.get(key, 1500.0),
            "games": self.team_games.get(key, 0),
            "points": self.team_points.get(key, 0),
            "formLast5": form_str,
            "formFactor": form_factor,
            "homeGames": home_n,
            "awayGames": away_n,
            "attackHome": self._weighted_goals(self.last8_home.get(key, []), True),
            "defenceHome": self._weighted_goals(self.last8_home.get(key, []), False),
            "attackAway": self._weighted_goals(self.last8_away.get(key, []), True),
            "defenceAway": self._weighted_goals(self.last8_away.get(key, []), False),
            "restDaysSinceLastMatch": rest_days,
            "lastMatchDate": last_game_date,
        }
