#!/usr/bin/env python3
"""Grava uma base de temporada reconciliada no Firestore (projeto brasileirao-predictor-2026).

Generalização de gravar_firestore_2022.py para as temporadas 2023-2026.
Destino (contrato §4.3): seasons/{season}/matches/{documentId}, onde
documentId = brasileirao-serie-a_{season}_{matchId}.

O matchId canônico varia por temporada, conforme a fonte principal:
  - 2023, 2024: id numérico da API-Football (fonte principal api-football,
    validada contra openfootball) — mesmo padrão da 2022.
  - 2025, 2026: id determinístico openfootball (of-{season}-rNN-...), porque
    o Worker está com o token da football-data.org inválido e o plano free
    da API-Football não cobre 2025-2026. Nestes arquivos,
    apiFootballFixtureId é null e estadio/cidade são null (o openfootball
    não traz estádio) — a validação aceita esses nulos e os conta, sem
    inventar dado nenhum.

A gravação vai via Admin SDK (conta de serviço), porque as regras atuais do
Firestore (firestore.rules, versão de 23/11/2026) não cobrem "seasons" — a
escrita pelo app (SDK cliente) seria negada.

Credencial da conta de serviço — NUNCA embutida neste script, em log ou em doc.
Uma destas formas, nesta ordem de prioridade:
  1. variável de ambiente FIREBASE_SERVICE_ACCOUNT_JSON com o JSON da chave
     (mesma convenção de scripts/atualizar_ranking.py);
  2. --service-account <caminho> para um arquivo JSON com a chave;
  3. variável de ambiente GOOGLE_APPLICATION_CREDENTIALS (caminho do arquivo).

Modo --dry-run: valida o arquivo local e mostra o que seria gravado, sem
tocar no Firestore e sem precisar da credencial nem da biblioteca
firebase-admin instalada.

Uso:
  python gravar_firestore.py --season 2023 --arquivo scripts/dados/api-football-2023.json --dry-run
  python gravar_firestore.py --season 2025 --arquivo scripts/dados/openfootball-2025.json
  FIREBASE_SERVICE_ACCOUNT_JSON='...' python gravar_firestore.py --season 2024 --arquivo scripts/dados/api-football-2024.json
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path

COMPETITION_ID = "brasileirao-serie-a"
IMPORTADOR = "gravar_firestore.py v1"
ESPERADO_JOGOS = 380
ESPERADO_RODADAS = 38
JOGOS_POR_RODADA = 10
TAMANHO_LOTE = 500  # limite do Firestore por batch

# Campos obrigatórios por jogo (contrato §4.3). estadio, cidade, hora e
# placarIntervalo NÃO estão aqui: nas temporadas cuja fonte principal é o
# openfootball (2025, 2026) eles podem ser null — a validação conta os
# nulos e os registra, sem falhar por isso.
OBRIGATORIOS = (
    "matchId",
    "documentId",
    "competitionId",
    "season",
    "editionId",
    "round",
    "data",
    "situacao",
    "mandante",
    "visitante",
    "placar",
    "vencedor",
    "fontes",
)


def falhar(mensagem: str) -> None:
    print(f"ERRO: {mensagem}", file=sys.stderr)
    raise SystemExit(1)


def arquivo_padrao(season: int) -> Path:
    """Procura o JSON da temporada em scripts/dados/ (api-football primeiro)."""
    base = Path(__file__).with_name("dados")
    for nome in (f"api-football-{season}.json", f"openfootball-{season}.json"):
        candidato = base / nome
        if candidato.exists():
            return candidato
    return base / f"api-football-{season}.json"


def carregar_jogos(caminho: Path) -> dict:
    if not caminho.exists():
        falhar(f"arquivo não encontrado: {caminho}")
    with caminho.open(encoding="utf-8") as arquivo:
        dados = json.load(arquivo)
    jogos = dados.get("jogos")
    if not isinstance(jogos, list):
        falhar("arquivo sem a lista 'jogos' esperada.")
    return dados


def validar(dados: dict, season: int) -> list[dict]:
    """Valida o arquivo local contra o contrato. Devolve a lista de jogos."""
    edition_id = f"{COMPETITION_ID}-{season}"
    erros: list[str] = []
    avisos: list[str] = []
    jogos = dados.get("jogos") or []

    if dados.get("competitionId") != COMPETITION_ID:
        erros.append(f"competitionId inesperado: {dados.get('competitionId')!r}")
    if dados.get("season") != season:
        erros.append(
            f"season do arquivo: {dados.get('season')!r} (esperado {season})"
        )
    if dados.get("editionId") != edition_id:
        erros.append(f"editionId inesperado: {dados.get('editionId')!r}")
    if len(jogos) != ESPERADO_JOGOS:
        erros.append(
            f"quantidade de jogos: {len(jogos)} (esperado {ESPERADO_JOGOS})"
        )

    ids_documento = Counter()
    ids_partida = Counter()
    por_rodada: dict[int, int] = Counter()
    nulos = Counter()
    for indice, jogo in enumerate(jogos):
        rotulo = f"jogo[{indice}]"
        for campo in OBRIGATORIOS:
            if jogo.get(campo) in (None, ""):
                erros.append(f"{rotulo}: campo obrigatório ausente/vazio: {campo}")
        for campo in ("estadio", "cidade", "hora", "placarIntervalo"):
            if jogo.get(campo) in (None, ""):
                nulos[campo] += 1
        ids_documento[jogo.get("documentId")] += 1
        ids_partida[jogo.get("matchId")] += 1
        if jogo.get("competitionId") != COMPETITION_ID:
            erros.append(f"{rotulo}: competitionId divergente")
        if jogo.get("season") != season:
            erros.append(f"{rotulo}: season divergente")
        if jogo.get("editionId") != edition_id:
            erros.append(f"{rotulo}: editionId divergente")
        rodada = jogo.get("round")
        if isinstance(rodada, int) and 1 <= rodada <= ESPERADO_RODADAS:
            por_rodada[rodada] += 1
        else:
            erros.append(f"{rotulo}: round inválido: {rodada!r}")
        esperado_doc = f"{COMPETITION_ID}_{season}_{jogo.get('matchId')}"
        if jogo.get("documentId") != esperado_doc:
            erros.append(
                f"{rotulo}: documentId {jogo.get('documentId')!r} "
                f"não segue o padrão {esperado_doc!r}"
            )
        placar = jogo.get("placar") or {}
        for lado in ("mandante", "visitante"):
            valor = placar.get(lado)
            if not isinstance(valor, int) or valor < 0:
                erros.append(f"{rotulo}: placar.{lado} inválido: {valor!r}")
        if jogo.get("situacao") != "FINISHED":
            erros.append(f"{rotulo}: situacao não finalizada: {jogo.get('situacao')!r}")
        for lado in ("mandante", "visitante"):
            time = jogo.get(lado) or {}
            if not time.get("nome"):
                erros.append(f"{rotulo}: {lado} sem nome: {time!r}")

    duplicados = [doc for doc, n in ids_documento.items() if n > 1]
    if duplicados:
        erros.append(f"documentIds duplicados: {duplicados}")
    duplicados_partida = [m for m, n in ids_partida.items() if n > 1]
    if duplicados_partida:
        erros.append(f"matchIds duplicados: {duplicados_partida}")
    if len(por_rodada) != ESPERADO_RODADAS:
        erros.append(
            f"rodadas presentes: {len(por_rodada)} (esperado {ESPERADO_RODADAS})"
        )
    for rodada in range(1, ESPERADO_RODADAS + 1):
        if por_rodada.get(rodada, 0) != JOGOS_POR_RODADA:
            erros.append(
                f"rodada {rodada}: {por_rodada.get(rodada, 0)} jogos "
                f"(esperado {JOGOS_POR_RODADA})"
            )

    # Tabela final recalculada a partir dos jogos e comparada com a do arquivo.
    tabela_arquivo = {
        linha.get("nome"): linha.get("pontos")
        for linha in (dados.get("tabelaFinalCalculada") or [])
        if isinstance(linha, dict)
    }
    pontos: dict[str, int] = defaultdict(int)
    for jogo in jogos:
        placar = jogo.get("placar") or {}
        casa = placar.get("mandante")
        fora = placar.get("visitante")
        if not isinstance(casa, int) or not isinstance(fora, int):
            continue
        nome_casa = (jogo.get("mandante") or {}).get("nome")
        nome_fora = (jogo.get("visitante") or {}).get("nome")
        if casa > fora:
            pontos[nome_casa] += 3
        elif casa < fora:
            pontos[nome_fora] += 3
        else:
            pontos[nome_casa] += 1
            pontos[nome_fora] += 1
    divergencias_tabela = {
        nome: (pontos.get(nome), esperado)
        for nome, esperado in tabela_arquivo.items()
        if pontos.get(nome) != esperado
    }
    if divergencias_tabela:
        erros.append(f"tabela final recalculada diverge: {divergencias_tabela}")

    if erros:
        print(f"Validação falhou com {len(erros)} erro(s):", file=sys.stderr)
        for erro in erros[:50]:
            print(f"  - {erro}", file=sys.stderr)
        raise SystemExit(1)
    if nulos:
        for campo, total in sorted(nulos.items()):
            avisos.append(f"{campo}: {total} jogo(s) com valor nulo (fonte não traz)")
    return jogos, avisos


def montar_documento(jogo: dict) -> dict:
    """Documento a gravar: o jogo reconciliado + metadados da importação."""
    documento = dict(jogo)
    documento["importador"] = IMPORTADOR
    return documento


def montar_processing(dados: dict, season: int, total_jogos: int) -> dict:
    return {
        "competitionId": COMPETITION_ID,
        "season": season,
        "editionId": f"{COMPETITION_ID}-{season}",
        "importador": IMPORTADOR,
        "totalJogos": total_jogos,
        "rodadas": ESPERADO_RODADAS,
        "fontePrincipal": dados.get("fontePrincipal"),
        "fonteValidacao": dados.get("fonteValidacao"),
        "dataImportacao": dados.get("dataImportacao"),
        "ultimaImportacao": datetime.now(timezone.utc).isoformat(),
    }


def obter_credencial(caminho_chave: str | None):
    """Devolve o dict da conta de serviço (nunca o imprime)."""
    if caminho_chave:
        caminho = Path(caminho_chave)
        if not caminho.exists():
            falhar(f"arquivo da conta de serviço não encontrado: {caminho}")
        with caminho.open(encoding="utf-8") as arquivo:
            return json.load(arquivo)
    bruto = os.environ.get("FIREBASE_SERVICE_ACCOUNT_JSON", "").strip()
    if bruto:
        return json.loads(bruto)
    caminho_env = os.environ.get("GOOGLE_APPLICATION_CREDENTIALS", "").strip()
    if caminho_env:
        caminho = Path(caminho_env)
        if not caminho.exists():
            falhar(f"GOOGLE_APPLICATION_CREDENTIALS aponta para arquivo ausente: {caminho}")
        with caminho.open(encoding="utf-8") as arquivo:
            return json.load(arquivo)
    falhar(
        "Nenhuma conta de serviço informada. Use --service-account <arquivo>, "
        "a variável FIREBASE_SERVICE_ACCOUNT_JSON ou GOOGLE_APPLICATION_CREDENTIALS."
    )


def gravar(db, jogos: list[dict], dados: dict, season: int) -> dict:
    from firebase_admin import firestore

    colecao = db.collection("seasons").document(str(season)).collection("matches")
    existentes = {doc.id for doc in colecao.stream()}
    criados = atualizados = 0
    for inicio in range(0, len(jogos), TAMANHO_LOTE):
        lote = db.batch()
        for jogo in jogos[inicio : inicio + TAMANHO_LOTE]:
            documento = montar_documento(jogo)
            documento["importadoEm"] = firestore.SERVER_TIMESTAMP
            ref = colecao.document(jogo["documentId"])
            if ref.id in existentes:
                atualizados += 1
            else:
                criados += 1
            lote.set(ref, documento, merge=True)
        lote.commit()
        print(f"  lote {inicio // TAMANHO_LOTE + 1}: {len(jogos[inicio : inicio + TAMANHO_LOTE])} documentos enviados.")
    processing_ref = (
        db.collection("seasons")
        .document(str(season))
        .collection("processing")
        .document(f"{COMPETITION_ID}-{season}")
    )
    processing = montar_processing(dados, season, len(jogos))
    processing["importadoEm"] = firestore.SERVER_TIMESTAMP
    processing_ref.set(processing, merge=True)
    print(
        f"  documento de controle gravado em "
        f"seasons/{season}/processing/{COMPETITION_ID}-{season}."
    )
    return {"criados": criados, "atualizados": atualizados}


def verificar(db, jogos: list[dict], season: int) -> None:
    """Lê de volta e confere contagem, rodadas e uma amostra campo a campo."""
    from firebase_admin import firestore  # noqa: F401  (garante o SDK carregado)

    colecao = db.collection("seasons").document(str(season)).collection("matches")
    lidos = {doc.id: doc.to_dict() or {} for doc in colecao.stream()}
    if len(lidos) != len(jogos):
        falhar(
            f"verificação: {len(lidos)} documentos no Firestore "
            f"(esperado {len(jogos)})"
        )
    por_rodada: dict[int, int] = Counter()
    for dados_doc in lidos.values():
        rodada = dados_doc.get("round")
        if isinstance(rodada, int):
            por_rodada[rodada] += 1
    if len(por_rodada) != ESPERADO_RODADAS or any(
        n != JOGOS_POR_RODADA for n in por_rodada.values()
    ):
        falhar(f"verificação: distribuição por rodada inesperada: {dict(sorted(por_rodada.items()))}")

    amostra = [jogos[0], jogos[189], jogos[-1]]
    campos_conferidos = (
        "matchId",
        "competitionId",
        "season",
        "editionId",
        "round",
        "data",
        "hora",
        "situacao",
        "estadio",
        "placar",
        "placarIntervalo",
        "vencedor",
        "openfootballMatchId",
    )
    for jogo in amostra:
        remoto = lidos.get(jogo["documentId"])
        if remoto is None:
            falhar(f"verificação: documento ausente: {jogo['documentId']}")
        divergencias = [
            campo for campo in campos_conferidos if remoto.get(campo) != jogo.get(campo)
        ]
        if divergencias:
            falhar(
                f"verificação: {jogo['documentId']} diverge nos campos: {divergencias}"
            )
    print(
        f"Verificação OK: {len(lidos)} documentos, {len(por_rodada)} rodadas x "
        f"{JOGOS_POR_RODADA} jogos, amostra de {len(amostra)} documentos conferida "
        "campo a campo."
    )


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Grava uma base de temporada reconciliada no Firestore via Admin SDK."
    )
    parser.add_argument(
        "--season",
        type=int,
        required=True,
        help="temporada a gravar (2023, 2024, 2025 ou 2026)",
    )
    parser.add_argument(
        "--arquivo",
        type=Path,
        default=None,
        help="arquivo JSON reconciliado (padrão: scripts/dados/api-football-{season}.json ou openfootball-{season}.json)",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="valida tudo e mostra o que seria gravado, sem tocar no Firestore",
    )
    parser.add_argument(
        "--service-account",
        help="caminho do arquivo JSON da conta de serviço (não use o arquivo da chave em repositório)",
    )
    args = parser.parse_args()

    season = args.season
    if season not in (2023, 2024, 2025, 2026):
        falhar(f"--season inválido: {season} (esperado 2023-2026)")
    arquivo = args.arquivo or arquivo_padrao(season)
    colecao = f"seasons/{season}/matches"
    processing_doc = f"seasons/{season}/processing/{COMPETITION_ID}-{season}"

    dados = carregar_jogos(arquivo)
    jogos, avisos = validar(dados, season)
    print(
        f"Validação OK: {len(jogos)} jogos, {ESPERADO_RODADAS} rodadas, "
        "documentIds únicos, tabela final confere com a oficial."
    )
    for aviso in avisos:
        print(f"  aviso: {aviso}")

    if args.dry_run:
        print(f"[dry-run] destino: {colecao}/{{documentId}}")
        print(f"[dry-run] documento de controle: {processing_doc}")
        print(f"[dry-run] seriam gravados {len(jogos)} documentos em lotes de até {TAMANHO_LOTE}.")
        print("[dry-run] nada foi escrito no Firestore.")
        return

    conta_servico = obter_credencial(args.service_account)
    import firebase_admin
    from firebase_admin import credentials, firestore

    if not firebase_admin._apps:
        firebase_admin.initialize_app(credentials.Certificate(conta_servico))
    db = firestore.client()
    resultado = gravar(db, jogos, dados, season)
    print(
        f"Gravação concluída: {resultado['criados']} criados, "
        f"{resultado['atualizados']} atualizados."
    )
    verificar(db, jogos, season)


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as exc:  # noqa: BLE001
        print(f"ERRO: {exc}", file=sys.stderr)
        raise SystemExit(1)
