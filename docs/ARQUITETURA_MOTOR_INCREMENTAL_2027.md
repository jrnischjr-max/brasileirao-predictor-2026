# Arquitetura do motor inteligente e incremental | Profeta 2027

Status: especificação técnica inicial, ainda sem ativação em produção.
Branch: `develop/2027`.
Edição-alvo: `brasileirao-serie-a-2027`.

## 1. Objetivo

Preparar as previsões fora do Android. O servidor mantém a base histórica, atualiza o estado estatístico dos clubes e publica previsões prontas. O aplicativo consulta e exibe os dados, sem reconstruir milhares de cálculos a cada abertura da aba ou rodada.

A edição 2026 permanece laboratório isolado. Nenhuma coleção, palpite, ranking, cache ou rotina 2026 deve ser sobrescrita por esta arquitetura.

## 2. Fontes e camadas de dados

### 2.1 Histórico fechado

Importar os jogos do Brasileirão Série A das temporadas 2022, 2023, 2024, 2025 e 2026. Cada partida deve preservar, quando disponível:

- competição, temporada e identificador estável da partida;
- rodada, data/hora, mandante e visitante com IDs estáveis;
- estádio/local, status e placar final;
- estatísticas da partida e fonte/proveniência;
- horário de coleta e versão do importador.

A importação deve ser idempotente: repetir uma temporada não pode duplicar partidas. Resultado corrigido pela fonte deve gerar atualização auditável, não uma segunda partida.

### 2.2 Estado estatístico pré-calculado

O processamento histórico gera estados por clube e por ponto de corte temporal, contendo no mínimo:

- rating Elo e parâmetros/versionamento;
- força ofensiva e defensiva;
- desempenho como mandante e visitante;
- forma recente (últimos 5 e 10 jogos);
- descanso entre partidas e sequência de jogos;
- indicadores de confrontos diretos, com peso limitado;
- tamanho da amostra e nível de confiança.

Não guardar somente um agregado final por temporada. Precisamos de snapshots por rodada/data para que uma previsão histórica use exclusivamente informações que já existiam naquele instante.

### 2.3 Cenário atual do elenco

Criar uma camada independente de contexto pré-jogo, alimentada por provedores externos substituíveis. Ela poderá consolidar:

- lesões, dúvidas e retornos;
- suspensões;
- convocações e indisponibilidade por seleções;
- provável escalação e escalação oficial;
- minutos recentes, carga/descanso e sequência de partidas;
- treinador e mudanças recentes, quando houver dado confiável.

Cada observação deve guardar clube/jogador, tipo, status, fonte, URL ou identificador da fonte, coletadoEm, atualizadoEm e confiança. Não tratar ausência de notícia como confirmação de disponibilidade. Conflitos entre fontes ficam explícitos para resolução por prioridade e confiança.

A integração com o provedor real depende de identificar e validar o contrato do Worker Cloudflare atualmente usado pelo app. O código-fonte desse Worker não está no repositório Android auditado; não presumir endpoints nem inventar respostas. Nenhum provedor pago deve ser contratado ou ativado sem decisão explícita.

## 3. Processamento incremental

### Carga inicial (uma vez)

1. Importar e validar as cinco temporadas históricas (2022–2026).
2. Normalizar nomes/IDs de clubes e partidas.
3. Reproduzir os jogos em ordem cronológica, sem usar informação futura.
4. Gerar snapshots de estado estatístico e métricas de validação.
5. Publicar a base histórica como versão identificada.

### Atualização normal

1. Detectar partidas finalizadas ou corrigidas desde o último cursor.
2. Atualizar apenas os jogos afetados e os estados posteriores necessários.
3. Ao encerrar uma rodada, consolidar o novo snapshot dos clubes.
4. Gerar/revisar previsões das partidas futuras afetadas.
5. Registrar o cursor, versão do motor e horário da atualização.

O processamento precisa ser idempotente e tolerar partidas adiadas, rodadas incompletas, resultados corrigidos e reexecução do job. Se uma correção histórica afetar a sequência Elo, reprocessar a partir do primeiro evento afetado, não recalcular a base inteira em toda consulta do app.

## 4. Ciclo de vida da previsão oficial

O palpite do motor é automático. O usuário não precisa salvá-lo. O palpite do usuário continua sendo um registro separado e opcional.

Cada partida terá:

- `PREVIEW_INITIAL`: primeira previsão estatística, baseada no histórico disponível;
- `CONTEXT_UPDATED`: revisões após novas informações de elenco/cenário;
- `LINEUP_CONFIRMED`: revisão após escalações oficiais, quando disponíveis;
- `LOCKED_AT_KICKOFF`: snapshot oficial congelado no início real da partida.

Todas as versões pré-jogo ficam preservadas, com timestamp, probabilidades 1X2, placar estimado, versão do motor, versão dos dados e fatores que alteraram a previsão. A versão congelada no início real é a referência oficial para avaliar acertos. Nenhuma informação publicada após o início pode alterar retroativamente esse snapshot.

Se o jogo for adiado antes do início, a previsão permanece revisável até o novo início real. Se a fonte corrigir o resultado depois, atualizar o resultado da partida sem modificar o palpite congelado.

## 5. Modelo de dados lógico

Os nomes abaixo são contratos lógicos, não caminhos Firestore já implantados:

- `historico_partidas/{competitionId}_{season}_{matchId}`: jogos históricos e metadados da fonte;
- `estado_equipes/{editionId}_{teamId}_{cutoff}`: estado estatístico por clube e corte temporal;
- `estatisticas_rodada/{editionId}_{round}`: snapshot consolidado da rodada;
- `contexto_partidas/{editionId}_{matchId}`: ausências, escalações e demais fatos atuais;
- `previsoes/{editionId}_{matchId}/versoes/{predictionVersion}`: versões imutáveis da previsão;
- `previsoes/{editionId}_{matchId}/oficial`: referência ao snapshot congelado e estado atual;
- `controle_processamento/{editionId}`: cursor, última rodada consolidada e versões de dados/modelo.

Todo documento competitivo carrega `competitionId`, `season` e `editionId`. A estrutura final de persistência só será definida depois de auditar as regras e consultas atuais do Firestore.

## 6. Modelo estatístico e validação

O Elo é a linha de base escolhida, combinada com estimativas de gols/Poisson e componentes contextuais somente após validação. As probabilidades 1X2 devem somar 100%, incluindo empate explicitamente.

Ajustes de elenco devem ser calibrados por importância/posição do jogador e qualidade do substituto, não por simples contagem de ausentes. Evitar dupla contagem entre lesão, convocação e escalação. Se a informação for incerta, reduzir o peso pelo nível de confiança.

A validação histórica será cronológica (walk-forward): para cada partida, usar somente dados disponíveis antes do corte daquela partida. Notícias, escalações e lesões históricas só podem entrar se houver arquivo temporal confiável; sem isso, não alegar que o teste reproduz o cenário real. Medir acurácia, Brier Score, log loss, Macro-F1, calibração e métricas separadas para casa/empate/fora. Não prometer meta de acerto antes de medir.

## 7. Consumo pelo Android

O app 2027 deverá consultar previsões prontas por temporada/rodada e apresentar:

- palpite oficial atual e probabilidades;
- horário da última atualização;
- estado da previsão (inicial, atualizada, escalação confirmada ou congelada);
- resumo das mudanças relevantes e fontes;
- indicação clara quando dados de elenco não estiverem disponíveis.

O app não recalcula o histórico completo nem salva manualmente o palpite do motor. O histórico do palpite do usuário e sua pontuação permanecem independentes.

## 8. Segurança e isolamento

- Manter 2026 intacto e continuar usando a branch `main` como laboratório.
- Toda implementação de produto 2027 ocorre em `develop/2027`.
- Não publicar Release, AAB ou deploy automático nesta fase.
- Não expor chaves de provedores no Android ou no repositório.
- O servidor grava previsões; o app tem somente leitura para previsões oficiais.
- Dados privados do usuário e ranking não entram na base histórica compartilhada.
- Não migrar nem apagar documentos existentes do Firestore sem plano e testes próprios.

## 9. Ordem de implementação

1. Localizar e auditar o código-fonte/contrato do Worker Cloudflare e as regras Firestore.
2. Confirmar cobertura e qualidade dos dados de 2022–2026.
3. Implementar importador histórico idempotente e testes de normalização.
4. Implementar snapshots estatísticos e reprocessamento incremental.
5. Construir backtest walk-forward e aprovar o modelo com métricas.
6. Implementar o ciclo de previsões versionadas e congelamento no início.
7. Integrar provedor de cenário atual e escalações com proveniência.
8. Adaptar Android 2027 para leitura de previsões prontas e preservar palpites do usuário.
9. Testar isolamento 2026/2027, adiamentos, correções e falhas de provedor.

## 10. Critérios de aceite

- Reimportar a mesma temporada não cria duplicatas.
- A base histórica cobre 2022–2026 e possui contagem/validação por temporada.
- Backtest não usa resultados ou notícias posteriores ao instante previsto.
- Atualizar uma rodada não exige recalcular a base histórica inteira.
- Cada alteração pré-jogo cria versão auditável.
- Previsão oficial é congelada no início real e nunca é reescrita por fatos posteriores.
- O app exibe previsão pronta sem ação manual de salvar o palpite do motor.
- Palpites pessoais e ranking 2026 continuam intactos.
- Build e testes da branch 2027 passam antes de qualquer ativação.
