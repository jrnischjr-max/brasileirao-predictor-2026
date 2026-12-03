# Diagnóstico técnico inicial da edição 2027

Data da auditoria: 2026-12-03
Branch de trabalho: `develop/2027`

## Objetivo

Preparar a edição pública **Brasileirão, o Profeta 2027** sem alterar o comportamento da edição-laboratório 2026 e sem misturar palpites, resultados ou pontuação entre temporadas.

## Constatações verificadas no código

### 1. Dados de jogos e cache

Arquivo: `app/src/main/java/br/com/jrnischjr/brasileiraopredictor/DadosBrasileirao.kt`

- O endereço do Worker está fixo em `BASE_URL`.
- O cache de jogos usa o nome `cache_jogos_2026.json`.
- O cache da classificação usa `cache_classificacao_2026.json`.
- O histórico usa `cache_historico_2025.json`.
- Os métodos públicos de consulta não recebem competição nem temporada como parâmetros.
- Os endpoints atuais são `fd-matches`, `fd-standings` e `fd-history`.

**Implicação:** antes de buscar a temporada 2027, precisamos definir um contrato explícito de competição/temporada no Worker e no cliente. O cache também deverá ser particionado por competição e temporada para impedir que dados antigos sejam exibidos na edição errada.

### 2. Filtro do motor de palpites

Arquivo: `app/src/main/java/br/com/jrnischjr/brasileiraopredictor/TelaPalpites.kt`

- A seleção de partidas usadas pelo motor filtra explicitamente `temporada == 2026`.
- Há comentários e variáveis que identificam a base como `base2026`.

**Implicação:** a temporada não deve ser simplesmente trocada por 2027 em um único ponto. O filtro deve receber uma temporada selecionada e manter os dados históricos separados da temporada-alvo.

### 3. Persistência dos palpites

Arquivo: `app/src/main/java/br/com/jrnischjr/brasileiraopredictor/HistoricoPalpitesNuvem.kt`

- O caminho atual é `users/{uid}/historicoPalpites/{idJogo}`.
- Os registros incluem um campo `temporada`, mas a coleção não é particionada por temporada.
- O carregamento atual recupera o histórico da coleção do usuário.

**Implicação:** o campo `temporada` ajuda a identificar registros, mas não basta para garantir isolamento nas consultas, atualizações e telas. Precisamos criar uma estratégia de leitura/escrita por temporada e manter compatibilidade de leitura com os documentos 2026 já existentes. Nenhum dado antigo deve ser movido ou apagado sem migração testada.

### 4. Ranking

Arquivo: `app/src/main/java/br/com/jrnischjr/brasileiraopredictor/MainActivity.kt`

- O Top 10 lê `rankings/2026` na coleção raiz `rankings`.
- Textos de interface apresentam `2026` explicitamente.

**Implicação:** o ranking 2027 deve usar uma chave própria, sem substituir o documento `rankings/2026`. A rotina que gera o ranking também deverá receber a temporada como parâmetro.

### 5. Identidade e build

- O `applicationId` atual é `br.com.jrnischjr.brasileiraopredictor`.
- O nome e os identificadores definitivos de publicação devem ser decididos antes de enviar o AAB à Play Store.
- O workflow existente de APK é direcionado à branch `main` e publica uma Release de laboratório.
- Foi criado `.github/workflows/validar-2027.yml` para compilar a branch `develop/2027` sem criar Release pública e guardar o APK de validação como artifact por 14 dias.

**Cuidado:** a compilação isolada é uma verificação técnica. Não é autorização para publicar ou distribuir a edição 2027. A execução do workflow ainda precisa ser confirmada no GitHub Actions.

## Contrato de temporada proposto

Criar uma única fonte de verdade no app, por exemplo:

- `competitionId = brasileirao-serie-a`
- `season = 2027`
- `editionId = brasileirao-serie-a-2027`

Toda consulta de jogos, cache, palpites, histórico, resultados e ranking deve receber essa identificação explicitamente.

A estrutura final de Firestore e o contrato HTTP do Worker serão definidos após auditar o Worker e os scripts que alimentam o ranking, para evitar incompatibilidade com a infraestrutura em produção.

## Próximas tarefas técnicas

1. Auditar o Worker Cloudflare e o gerador de ranking, identificando onde a temporada 2026 é selecionada.
2. Especificar o contrato de temporada e os identificadores estáveis de partidas/clubes.
3. Implementar a camada de temporada no cliente, inicialmente mantendo 2026 como padrão.
4. Criar testes que comprovem que a consulta/edição 2027 não lê nem altera palpites ou ranking 2026.
5. Somente depois ativar a temporada 2027 com os dados oficiais disponíveis.

## Fora de escopo nesta etapa

- Não alterar o motor estatístico.
- Não migrar nem apagar dados do Firestore.
- Não trocar o `applicationId` ainda.
- Não publicar Release, AAB ou atualização automática 2027.
- Não alterar a branch `main` com mudanças de produto 2027.

## Critério para avançar

A próxima implementação só deve começar quando o contrato atual do Worker, do Firestore e do ranking estiver documentado. O requisito principal é isolamento verificável entre temporadas, com preservação integral dos registros de 2026.
