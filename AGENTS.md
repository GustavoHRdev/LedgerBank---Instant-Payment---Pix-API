# AGENTS.md — Contrato Operacional e Invariantes de Arquitetura (LedgerBank)

Este repositório utiliza um fluxo híbrido entre agente em nuvem (**Muse**, acionado sob demanda) e agentes locais com runtime completo (**Hermes**: `devrascunho` e `auditorqa`). Leia este arquivo antes de abrir Issues, criar branches, alterar código ou revisar PRs.

## 1. Divisão de Papéis

### Muse (Nuvem — QA de Arquitetura, Especificação & Revisão, sob demanda)
- **Foco principal:** auditoria de consistência transacional, contratos REST, especificação de Issues com critérios de aceite, testes de caracterização e revisão semântica de PRs.
- **Limite de código:** restrito a ajustes pequenos e isolados, acompanhados de teste unitário/integração no mesmo PR e validados pelo CI.
- **Escalar via Issue (não implementar sem runtime):** mudanças em fluxos de saldo/concorrência, topologia RabbitMQ, migrações PostgreSQL e refatorações multi-arquivo.
- **Memória compartilhada:** ao fechar uma decisão arquitetural relevante com o mantenedor, sugira registrá-la na seção 3 deste `AGENTS.md`.

### Agentes Locais — Hermes (`devrascunho` / `auditorqa`) & Mantenedor
- **Foco principal:** implementação de features, mensageria, locks/transações de banco e refatorações validadas localmente com compilador, Docker (PostgreSQL/RabbitMQ) e suíte de testes antes do push.
- **Infra e CI:** alterações em `.github/workflows/*.yml`, Docker Compose e variáveis de ambiente são feitas exclusivamente via ambiente local autenticado.

## 2. Protocolo de Git e Handoff
1. **Branches por intenção:** `spec/*` (documentação/arquitetura), `test/*` (caracterização/estabilidade), `fix/*` (correções) e `feat/*` (evoluções), evitando commits diretos na `main`.
2. **Fluxo padrão:** especificação na Issue (ou teste reproduzindo o cenário) -> implementação e validação local -> PR aberto -> revisão semântica -> CI verde e aprovação explícita do mantenedor antes do merge.
3. **Workflows protegidos:** agentes em nuvem não editam `.github/workflows/*`; sugestões de pipeline devem ser postadas em comentário de Issue ou PR.

## 3. Regras de Domínio e Arquitetura (Fonte de Verdade)

Alterações de código devem preservar estas invariantes salvo aprovação explícita do mantenedor:

- **[FIN-01] Atomicidade e Transactional Outbox:** movimentações financeiras e geração de eventos de mensageria ocorrem na mesma transação relacional (PostgreSQL) via tabela de Outbox. Publicação direta no broker fora do fluxo transacional não é permitida em operações que alteram saldo.
- **[FIN-02] Idempotência e Concorrência:** comandos de transferência/liquidação e consumidores RabbitMQ devem ser idempotentes (chaves de idempotência / constraints únicas) e resistentes a condições de corrida em requisições simultâneas sobre a mesma conta.
- **[FIN-03] Precisão Monetária:** valores financeiros utilizam tipos decimais exatos (`BigDecimal` / `NUMERIC` com escala definida), evitando ponto flutuante binário (`double`/`float`).
- **[FIN-04] Testes Assíncronos Determinísticos:** testes envolvendo RabbitMQ, workers de Outbox ou processamento eventual devem sincronizar estado com `Awaitility` (limites explícitos e asserções de estado), evitando `Thread.sleep` fixo que gera flakiness no CI.
- **[FIN-05] Higiene de Portfólio Público:** não incluir credenciais reais, IPs internos, nomes ou regras de negócio privadas de terceiros em código, testes, commits ou comentários.

## 4. Checklist Rápido de Revisão (PR Gate)
- [ ] A mudança preserva consistência de saldo, Outbox e idempotência (`[FIN-01]` a `[FIN-03]`)?
- [ ] Testes assíncronos usam `Awaitility` e passam de forma determinística no CI?
- [ ] Migrações ou mudanças de schema possuem compatibilidade e estratégia de rollback?
- [ ] Novas dependências foram justificadas separadamente de mudanças de regra de negócio?
