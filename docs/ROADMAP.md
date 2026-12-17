# Roadmap

Este arquivo registra o estado das fases do LedgerBank. A Fase 1 entregou o fluxo PIX assíncrono com ledger imutável, idempotência, outbox, testes E2E e CI. A Fase 2 fechou a operação financeira e a observabilidade. QR Code dinâmico e `balance_snapshots` foram movidos explicitamente para a Fase 3: são produto novo/otimização, não requisitos para finalizar o fluxo atual com segurança.

## Fase 2 — Operação financeira e observabilidade (entregue)

### Concorrência e idempotência

- Intake serializado por `(account_id, idempotency_key)` com `pg_advisory_xact_lock`, mantendo a restrição única como guarda final; payload divergente continua `409`.
- Liquidação serializada por transferência, com guarda de estados terminais mesmo para evento duplicado com outro `message_id`.
- Pagador e recebedor travados com `SELECT ... FOR UPDATE` em ordem canônica de UUID; auto-transferência trava a conta uma vez.
- `entry_sequence` monotônica em `payment_db.ledger_entries` para ordenação determinística do `running_balance`, com backfill por `created_at, id` e default de sequence para inserts manuais.
- Restrição única em `(transfer_id, entry_type)` como guarda de banco contra efeito financeiro duplicado.
- Saldo exposto pelo Payment Service (`GET /accounts/{accountId}/balance`), dono do ledger autoritativo; endpoint antigo do Account Service removido.

### Reconciliação do ledger

- Job agendado no Payment Service compara o saldo assinado por `entry_type` (`CREDIT`/`REVERSAL_CREDIT` e `DEBIT`/`REVERSAL_DEBIT`) com o último `running_balance` por `entry_sequence`.
- Execuções e divergências ficam em `ledger_reconciliation_runs` e `ledger_reconciliation_divergences`, com log estruturado e métricas.
- O job nunca altera dados financeiros automaticamente.
- Teste cobre divergência artificial e a trilha auditável.

### `expires_at` em `processed_messages` e job de limpeza

- Coluna `expires_at` nos dois serviços, com backfill de 30 dias para registros existentes.
- TTL configurável por serviço (`PROCESSED_MESSAGE_TTL`, padrão `P30D`).
- Job horário de limpeza em lotes configuráveis, com métrica de registros removidos.
- A guarda de estados terminais preserva a proteção financeira mesmo depois da expiração do registro de mensagem.

### Métricas com Micrometer + Grafana

- Spring Boot Actuator + Micrometer/Prometheus nos dois serviços, expondo apenas `health`, `info`, `metrics` e `prometheus`.
- Métricas de intake, liquidação, duração de processamento, outbox, limpeza de mensagens e reconciliação.
- Prometheus e Grafana no `docker-compose.yml`, com datasource e dashboard **LedgerBank — Overview** provisionados.

## Fase 3 — Produto e otimização (futuro)

### QR Code dinâmico com `fund_reservations` e expiração

Objetivo: permitir cobranças PIX temporárias, com reserva de fundos antes da liquidação final.

Escopo previsto:
- Criar tabela `fund_reservations` com valor, conta origem, chave destino, status e `expires_at`.
- Reservar saldo de forma transacional antes de aceitar uma cobrança.
- Expirar reservas não confirmadas por job agendado.
- Garantir que reserva expirada não possa ser liquidada.
- Expor endpoints para criar, consultar e cancelar QR Codes dinâmicos.

Critério de aceite:
- Reserva válida bloqueia o valor até liquidação ou expiração.
- Reserva expirada libera o saldo.
- Duas reservas concorrentes não podem consumir o mesmo saldo.

### `balance_snapshots`

Objetivo: otimizar a leitura de saldo em contas com histórico muito longo sem abandonar o ledger imutável. Hoje a leitura comum usa o último `running_balance` por `entry_sequence`; snapshots só se justificam se medições mostrarem custo relevante de reconciliação/consulta histórica.
