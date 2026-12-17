# LedgerBank — Instant Payment PIX API

[![CI](https://github.com/GustavoHRdev/LedgerBank---Instant-Payment---Pix-API/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/GustavoHRdev/LedgerBank---Instant-Payment---Pix-API/actions/workflows/ci.yml)

Sistema bancário simplificado com transferências PIX assíncronas, modelagem financeira imutável e mecanismos de consistência distribuída.

---

## Por que este projeto existe

A maioria dos projetos de portfólio que implementam transferências faz:

```java
account.setSaldo(account.getSaldo() - valor); // ❌
repository.save(account);
```

Isso quebra em produção. Race conditions, saldo negativo indevido, dinheiro que some entre serviços.

Este projeto foi construído para demonstrar como um sistema financeiro real funciona:
- O saldo não é armazenado na linha da conta; a liquidação registra lançamentos no ledger do Payment Service
- O Outbox Pattern persiste a intenção de publicação junto com a operação de negócio e permite novas tentativas
- Mensagens podem ser entregues novamente; o processamento idempotente protege os efeitos financeiros
- Falhas são cidadãos de primeira classe — estados explícitos e DLQ

O fluxo aceita redelivery e não promete entrega única. No Payment Service, a verificação de `message_id`, a restrição única em `processed_messages`, o lock por transferência e a guarda de estados terminais protegem os efeitos financeiros contra processamento repetido — inclusive quando um evento duplicado chega com outro `message_id`.

---

## Arquitetura

```
┌─────────────────────────────────────────────────────────────┐
│                        Client                               │
└──────────────────────────┬──────────────────────────────────┘
                           │ POST /pix/transfers
                           │ Idempotency-Key header
                           ▼
┌─────────────────────────────────────────────────────────────┐
│                   account-service :8081                     │
│                                                             │
│  ┌─────────────┐   ┌──────────────┐   ┌─────────────────┐   │
│  │  Controller │──▶│TransferRequest│──▶│  OutboxPublisher│  │
│  └─────────────┘   │   Service    │   │  (@Scheduled)   │   │
│                    └──────────────┘   └────────┬────────┘   │
│                    (mesma transação)            │           │
│  ┌──────────────────────────────────┐           │           │
│  │  transfer_requests               │           │           │
│  │  idempotency_records             │           │           │
│  │  outbox_events ◀─────────────────┘           │           │
│  └──────────────────────────────────┘           │           │
└─────────────────────────────────────────────────┼───────────┘
                                                  │ pix.events
                                                  │ transfer.requested
                                                  ▼
                                        ┌─────────────────┐
                                        │    RabbitMQ     │
                                        │  pix.events     │
                                        │  (direct)       │
                                        └────────┬────────┘
                                                 │
                           ┌─────────────────────┼──────────────────────┐
                           │                     │                      │
                    transfer.requested    transfer.completed      transfer.failed
                           │                     │                      │
                           ▼                     ▼                      ▼
┌──────────────────────────────┐   ┌─────────────────────────────────────────┐
│     payment-service :8082    │   │            account-service              │
│                              │   │                                         │
│  PixTransferRequestedConsumer│   │  PixTransferCompletedConsumer           │
│         │                    │   │  PixTransferFailedConsumer              │
│         ▼                    │   │         │                               │
│  TransferLiquidationService  │   │         ▼                               │
│         │                    │   │  TransferNotificationService            │
│  SELECT FOR UPDATE (lock)    │   │  (atualiza status + audit_events)       │
│  INSERT DEBIT (ledger)       │   └─────────────────────────────────────────┘
│  INSERT CREDIT (ledger)      │
│  outbox_events ──────────────┼──▶ pix.events / transfer.completed
└──────────────────────────────┘
```

---

## Decisões técnicas

### Ledger da liquidação e saldo da conta

`accounts` não armazena uma coluna de saldo. O Payment Service mantém o histórico financeiro em `payment_db.ledger_entries`, que inclui `running_balance` em cada lançamento e uma `entry_sequence` monotônica para ordenação determinística (timestamps podem empatar dentro da mesma transação). A leitura do saldo usa o último `running_balance` por `entry_sequence`; se não houver lançamentos, o serviço calcula o saldo a partir dos tipos `CREDIT`, `DEBIT`, `REVERSAL_CREDIT` e `REVERSAL_DEBIT`.

Como o Payment Service é o dono do ledger autoritativo, o saldo é exposto por ele em `GET http://localhost:8082/accounts/{accountId}/balance`. O Account Service possui uma tabela legada `ledger_entries` em `account_db`, que não recebe os lançamentos da liquidação; o antigo endpoint de saldo do Account Service foi removido para não retornar um valor sabidamente errado.

```sql
-- ❌ O que a maioria faz
UPDATE accounts SET saldo = saldo - 150.00 WHERE id = ?

-- ✅ Exemplo da tabela payment_db.ledger_entries
INSERT INTO ledger_entries
    (id, account_id, transfer_id, entry_type, amount, running_balance, created_at)
VALUES
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
     '11111111-1111-1111-1111-111111111111',
     'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
     'DEBIT', 150.0000, 850.0000, now());
```

Com saldo mutável em `accounts`, duas transferências simultâneas poderiam ler `1000.00`, subtrair `150.00` e gravar ambas `850.00`. O Payment Service bloqueia pagador e recebedor com `SELECT ... FOR UPDATE`, sempre em ordem canônica de UUID para evitar deadlock entre transferências em direções opostas (uma auto-transferência trava a conta uma única vez). Assim, créditos concorrentes para o mesmo recebedor também mantêm o `running_balance` consistente. Uma restrição única em `(transfer_id, entry_type)` é a última guarda no banco contra efeito financeiro duplicado.

O histórico do Payment Service registra valores positivos e o tipo do lançamento; o cálculo do saldo soma créditos e subtrai débitos. `running_balance` é um saldo acumulado persistido por lançamento, não uma coluna da tabela `accounts`.

### `BigDecimal` — por que não `double`

```java
// ❌ ponto flutuante binário
double a = 0.1 + 0.2; // = 0.30000000000000004

// ✅ decimal exato
BigDecimal a = new BigDecimal("0.1").add(new BigDecimal("0.2")); // = 0.3
```

Em dinheiro, imprecisão não existe. No banco: `DECIMAL(19,4)`. Na API: `amount` trafega como `String` JSON para evitar que o runtime deserialize como `double` antes de chegar no código.

### Outbox Pattern — por que não publicar direto no RabbitMQ

```
❌ Sem Outbox:
  1. commit no banco           ← processo morre aqui
  2. rabbitTemplate.send()     ← nunca executa
  resultado: banco tem a transferência, fila não tem o evento

✅ Com Outbox:
  1. INSERT outbox_events }
  2. INSERT transfer_request } mesma transação — ou tudo ou nada
  3. @Scheduled lê outbox e publica na fila
  resultado: a intenção de publicação fica persistida e pode ser tentada novamente
```

O envio ao RabbitMQ e a atualização do estado da Outbox não formam uma transação distribuída. Falhas podem deixar o evento pendente para retry ou causar publicação repetida; entrega depende também do publisher, do broker e da configuração operacional.

### Idempotência da solicitação

`idempotency_records` associa a chave, o hash do payload e a transferência criada. Antes do check-and-create, o serviço adquire um `pg_advisory_xact_lock` derivado de `(account_id, idempotency_key)`: requisições simultâneas com a mesma chave são serializadas, a primeira cria transferência + outbox + registro de idempotência e as demais observam o registro commitado e retornam a mesma transferência. Payload diferente com a mesma chave continua retornando `409`. A restrição única em `(account_id, idempotency_key)` permanece como guarda final no banco, e a corrida é coberta por teste de integração com requisições HTTP concorrentes.

### Estados de transação

```
PENDING ──▶ PROCESSING ──▶ COMPLETED
                       └──▶ FAILED      (dinheiro nunca saiu)
                       └──▶ REVERSED    (débito ocorreu, crédito falhou)
```

`FAILED` e `REVERSED` são estados diferentes por uma razão contábil: `FAILED` significa que nenhuma entrada foi feita no ledger. `REVERSED` significa que há um `DEBIT` e um `REVERSAL_CREDIT` registrados — o efeito econômico é zero, mas a trilha existe.

`COMPLETED`, `FAILED` e `REVERSED` são terminais: um evento duplicado para uma transferência terminal não liquida de novo nem emite outro evento de conclusão/falha, mesmo com `message_id` diferente ou depois que o registro em `processed_messages` expirou.

---

## Stack

| Camada | Tecnologia | Por quê |
|---|---|---|
| Runtime | Java 21 | Versão usada pelos módulos e imagens Docker |
| Framework | Spring Boot 3.5 | Ecossistema maduro, integração nativa com RabbitMQ e JPA |
| Banco | PostgreSQL 16 | ACID real, `SELECT FOR UPDATE`, `DECIMAL(19,4)` |
| Idempotência | PostgreSQL | `idempotency_records` no `account_db` e `processed_messages` nos serviços |
| Fila | RabbitMQ 3.13 | Direct exchanges, filas duráveis, DLQ e management UI |
| Migrations | Flyway | Histórico versionado, sem surpresa entre ambientes |
| Testes | Testcontainers + Awaitility | PostgreSQL e RabbitMQ em containers; recuperação também usa injeção de falha |
| Observabilidade | Actuator + Micrometer + Prometheus + Grafana | Métricas de intake, liquidação, outbox, reconciliação e HTTP com dashboard provisionado |
| Container | Docker + Docker Compose | Stack completa com um comando |

---

## Como rodar

**Pré-requisitos:** Docker Desktop, JDK 21

```bash
# clona o repositório
git clone https://github.com/GustavoHRdev/LedgerBank---Instant-Payment---Pix-API.git
cd "LedgerBank---Instant-Payment---Pix-API"

# sobe toda a stack
docker compose up --build
```

No Windows, os scripts `.sh` do diretório `docker/` são mantidos com line ending `LF` via `.gitattributes`. Isso evita erro de inicialização do PostgreSQL ao executar `docker/postgres/init-multiple-dbs.sh`.

Aguarda as linhas:
```
account-service | Started AccountServiceApplication
payment-service | Started PaymentServiceApplication
```

Documentação interativa da API:
- Account Service Swagger UI: `http://localhost:8081/swagger-ui.html`
- Account Service OpenAPI JSON: `http://localhost:8081/api-docs`
- Payment Service Swagger UI: `http://localhost:8082/swagger-ui.html`
- Observabilidade: Prometheus em `http://localhost:9090` e Grafana em `http://localhost:3000` (dashboard **LedgerBank — Overview** provisionado; acesso anônimo somente leitura para uso local)

### Swagger UI

Solicitação de transferência PIX:

![Swagger UI - Solicitação PIX](docs/assets/swagger-transfer-request.png)

Resposta `202 Accepted`:

![Swagger UI - Resposta PIX](docs/assets/swagger-transfer-response.png)

---

## Testando o fluxo

### 1. Transferência PIX (happy path)

```bash
curl -X POST http://localhost:8081/pix/transfers \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: meu-uuid-unico" \
  -d '{
    "sourceAccountId": "11111111-1111-1111-1111-111111111111",
    "destinationPixKey": "bob@example.com",
    "amount": "150.00",
    "currency": "BRL"
  }'
```

Resposta imediata (`202 Accepted`):
```json
{ "transferRequestId": "uuid", "status": "PENDING" }
```

### 2. Polling de status

```bash
curl http://localhost:8081/pix/transfers/{transferRequestId}
```

Após ~3 segundos:
```json
{
  "transferId": "uuid",
  "status": "COMPLETED",
  "amount": "150.0000",
  "completedAt": "2026-05-21T03:20:12.542237Z"
}
```

### 3. Verificar ledger (prova de imutabilidade)

```bash
docker compose exec postgres psql -U pixuser -d payment_db \
  -c "SELECT entry_sequence, account_id, entry_type, amount, running_balance FROM ledger_entries ORDER BY entry_sequence;"
```

```
 account_id                            | entry_type | amount    | running_balance
---------------------------------------+------------+-----------+----------------
 11111111-1111-1111-1111-111111111111  | CREDIT     | 1000.0000 | 1000.0000   ← seed
 11111111-1111-1111-1111-111111111111  | DEBIT      |  150.0000 |  850.0000   ← transferência
 22222222-2222-2222-2222-222222222222  | CREDIT     |  150.0000 |  150.0000   ← recebimento
```

### 4. Idempotência (mesmo request, sem duplicação)

```bash
# segundo request com a mesma Idempotency-Key
curl -X POST http://localhost:8081/pix/transfers \
  -H "Idempotency-Key: meu-uuid-unico" \
  ...

# ledger permanece com 3 entradas — não duplicou
docker compose exec postgres psql -U pixuser -d payment_db \
  -c "SELECT COUNT(*) FROM ledger_entries;"
# count = 3
```

### 5. Consultar saldo (Payment Service, dono do ledger)

```bash
curl http://localhost:8082/accounts/11111111-1111-1111-1111-111111111111/balance
curl http://localhost:8082/accounts/22222222-2222-2222-2222-222222222222/balance
```

```json
{ "accountId": "11111111-1111-1111-1111-111111111111", "balance": 850.0000, "currency": "BRL" }
```

### 6. Saldo insuficiente

```bash
curl -X POST http://localhost:8081/pix/transfers \
  -H "Idempotency-Key: outro-uuid" \
  -d '{ ..., "amount": "99999.00" }'

# polling retorna:
# { "status": "FAILED", "failureReason": "INSUFFICIENT_BALANCE" }
```

---

## Rodando os testes de integração

> **Windows + Docker Desktop:** os dois módulos incluem
> `src/test/resources/docker-java.properties` com `api.version=1.44`.
> Configure o endpoint do Docker Desktop antes de rodar os comandos abaixo:
>
> ```properties
> api.version=1.44
> ```
>
> E rode com a variável de ambiente:
>
> ```powershell
> $env:DOCKER_HOST='npipe:////./pipe/dockerDesktopLinuxEngine'
> mvn -f account-service/pom.xml test
> mvn -f payment-service/pom.xml test
> ```
>
> Linux e macOS não precisam dessa configuração.

Execute ambos os comandos a partir da raiz do repositório; cada um roda a
suíte do módulo indicado, como os dois passos do workflow de CI.

```bash
mvn -f account-service/pom.xml test
mvn -f payment-service/pom.xml test
```

Os testes de integração do Account Service sobem PostgreSQL, RabbitMQ e o `payment-service` em containers Testcontainers para exercitar o fluxo E2E de transferência.

Os testes de integração do Payment Service utilizam PostgreSQL 16 e RabbitMQ via Testcontainers.

- `ConcurrentTransferIntakeTest` dispara requisições HTTP simultâneas com a mesma `Idempotency-Key` e payload e valida uma única transferência/outbox/ledger, além de `409` para payload divergente.
- `ConcurrentMessageIdempotencyTest` valida duas chamadas concorrentes com o mesmo `message_id`; apenas uma persiste débito, crédito, evento de conclusão e registro em `processed_messages`.
- `LiquidationConcurrencyTest` valida créditos concorrentes para o mesmo recebedor, duplicidade de eventos terminais com `message_id` diferente e auto-transferência.
- `PaymentOperationsTest` valida o endpoint de saldo por `entry_sequence`, a reconciliação com divergência artificial e a limpeza de `processed_messages` expiradas.
- `MessagingRecoveryTest` deixa uma mensagem na fila com o listener parado e depois o inicia; simula a janela após commit e antes do ACK usando `basicGet` sem confirmação, chama o orquestrador e fecha o canal para provocar redelivery; também injeta falha de conexão no `RabbitTemplate` para verificar a recuperação da publicação da Outbox.

No cenário de indisponibilidade do broker, a exceção é injetada no cliente de publicação; o container RabbitMQ não é interrompido. Os resultados cobrem esses cenários específicos, não todos os modos de falha e recuperação possíveis.

---

## Estrutura do projeto

```
├── account-service/        # intake de transferências, idempotência, status
│   ├── src/main/
│   │   ├── controller/     # endpoints REST
│   │   ├── service/        # regras de negócio
│   │   ├── domain/         # entidades e repositórios
│   │   └── infra/          # RabbitMQ, scheduling, segurança
│   └── src/test/
│       └── integration/    # Testcontainers
│
├── payment-service/        # liquidação transacional, ledger, worker
│   ├── src/main/
│   │   ├── worker/         # consumidor RabbitMQ
│   │   ├── service/        # lock pessimista, DEBIT/CREDIT
│   │   └── domain/         # LedgerEntry, TransferRequest
│   └── src/main/resources/
│       └── db/migration/   # Flyway
│
├── docker-compose.yml      # stack completa local
└── docker/
    ├── postgres/
    │   └── init-multiple-dbs.sh
    ├── prometheus/
    │   └── prometheus.yml
    └── grafana/
        ├── provisioning/
        └── dashboards/
```

---

## Filas RabbitMQ

| Fila | Produzida por | Consumida por |
|---|---|---|
| `payment.transfer-processor` | account-service | payment-service |
| `account.notification-sender.completed` | payment-service | account-service |
| `account.notification-sender.failed` | payment-service | account-service |
| `pix.dead-letter` | RabbitMQ (após retries) | investigação manual |

Painel de administração: `http://localhost:15672` (pixuser/pixpass)

---

## Operação e observabilidade

- **Reconciliação do ledger:** job agendado no Payment Service (padrão: primeira execução após 1h, depois a cada 6h; configurável por `app.operations.ledger-reconciliation-initial-delay` e `app.operations.ledger-reconciliation-delay`) compara, por conta, o saldo assinado por `entry_type` com o último `running_balance` por `entry_sequence`. Divergências são gravadas em `ledger_reconciliation_runs`/`ledger_reconciliation_divergences`, emitidas em log estruturado e em métricas; nenhum dado financeiro é corrigido automaticamente.
- **Retenção de `processed_messages`:** cada registro nasce com `expires_at = processed_at + TTL` (padrão `P30D`, configurável por `PROCESSED_MESSAGE_TTL`/`app.operations.processed-message-ttl` em cada serviço) e um job horário remove expirados em lotes (`PROCESSED_MESSAGE_CLEANUP_BATCH_SIZE`, padrão 1000; `PROCESSED_MESSAGE_CLEANUP_MAX_BATCHES`, padrão 10). A guarda de estados terminais continua protegendo transferências mesmo após a expiração do registro de mensagem.
- **Métricas:** os dois serviços expõem apenas `health`, `info`, `metrics` e `prometheus` no Actuator. Há contadores de intake (`ledgerbank_transfer_requests_total`), liquidação (`ledgerbank_liquidation_total`), processamento/duração, outbox, limpeza de mensagens e reconciliação. O Compose sobe Prometheus e Grafana com o dashboard **LedgerBank — Overview** provisionado.

> Antes de aplicar a migration `V3` do Payment Service em um banco com dados existentes, verifique se há duplicidades em `(transfer_id, entry_type)` em `ledger_entries`: a nova restrição única falhará se já existirem efeitos duplicados, o que deve ser investigado como divergência contábil em vez de apagado automaticamente.

## Próximas evoluções (fase 3)

Roadmap detalhado: [`docs/ROADMAP.md`](docs/ROADMAP.md)

| Melhoria | Objetivo | Impacto técnico |
|---|---|---|
| QR Code dinâmico com `fund_reservations` e expiração | Criar cobranças PIX temporárias com reserva de saldo antes da liquidação | Evita overbooking de saldo e aproxima o fluxo de cobrança do mundo real |
| `balance_snapshots` | Otimizar leitura de saldo em contas com histórico longo | Reduz custo de consulta sem abandonar ledger imutável; hoje o último `running_balance` por `entry_sequence` já evita somar o histórico na leitura comum |
