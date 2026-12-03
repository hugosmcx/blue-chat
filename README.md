# Blue Chat

Aplicativo Android de mensagens locais entre pessoas que combinaram previamente a comunicação. O transporte será exclusivamente Bluetooth; não haverá dependência de Internet ou de um servidor.

## Escopo

- **Transporte previsto:** Bluetooth Classic RFCOMM/SPP.
- **Protocolo v1:** quadros binários, sem JSON; texto e transferência de áudio em blocos.
- **Primeira versão funcional:** troca de mensagens de texto entre dispositivos pareados.
- **Banco local:** SQLite usando `SQLiteOpenHelper`.
- **Mídia:** gravação AAC e transferência de áudio em blocos estão implementadas; imagens e vídeos continuam fora do escopo atual.
- **Lista de contatos:** exibe somente dispositivos Bluetooth já pareados pelo Android; o app não faz descoberta geral nem pareamento automático.

## Progresso atual

- [x] Tela inicial com pesquisa, estado do Bluetooth, atualização e lista de dispositivos pareados.
- [x] Tela de conversa com envio para a fila local, histórico e estados de entrega.
- [x] Declaração das permissões Bluetooth e do serviço em primeiro plano para dispositivos conectados.
- [x] `BluetoothForegroundService` com notificação persistente, escuta RFCOMM, despacho da fila e confirmação de mensagens.
- [x] `DBHelper` com fila de saída persistente, UUIDs de mensagem e deduplicação de recebidas.
- [x] Protocolo binário v1 com codec, integração RFCOMM e testes unitários do codec.
- [x] Atualização da conversa quando o serviço recebe mensagens ou confirma entregas.
- [x] Notificações por conversa para novas mensagens recebidas; retransmissões deduplicadas não geram alertas repetidos.
- [x] Gravação AAC de baixa taxa, até 120 segundos, com reprodução, exclusão e envio manual pelo histórico.
- [x] Transferência de áudio em blocos com sequência, limite de tamanho, SHA-256, persistência antes do ACK e deduplicação por UUID.

## Protocolo binário v1

Cada quadro usa big-endian e tem este formato:

| Campo | Tamanho | Definição |
|---|---:|---|
| Magic | 2 bytes | `0x42 0x43` (`BC`) |
| Versão | 1 byte | `0x01` |
| Tipo | 1 byte | `0x01` texto, `0x02` ACK, `0x03` erro, `0x04` início de áudio, `0x05` bloco de áudio, `0x06` fim de áudio |
| ID da mensagem | 16 bytes | UUID em ordem de bytes big-endian |
| Tamanho do payload | 4 bytes | Comprimento em bytes, unsigned, big-endian |
| Payload | Variável | Depende do tipo |

O payload tem limite de 4096 bytes. Mensagens de texto vazias ou UTF-8 inválido são rejeitados. ACK reutiliza o ID do quadro confirmado e não tem payload. Códigos de erro v1: `0x01` tipo não suportado, `0x02` payload inválido, `0x03` mensagem muito grande e `0x04` erro interno.

Para áudio, `AUDIO_START` contém codec (AAC em contêiner MP4), duração em milissegundos (4 bytes), tamanho em bytes (4 bytes) e SHA-256 (32 bytes). Cada `AUDIO_CHUNK` contém o número sequencial (4 bytes) e até 4092 bytes do arquivo. `AUDIO_END` não tem payload. O limite é 120 segundos e 2 MiB por arquivo.

O leitor diferencia fim limpo do fluxo de quadro incompleto, suporta leituras parciais e permite ler quadros consecutivos sem assumir que uma operação de leitura equivale a uma mensagem. O codec está em `MessageFrame`.

O serviço usa RFCOMM seguro com o UUID `d9bce3f0-5d5a-4a0f-8b5a-42aef1ed8e01`. Ele mantém a escuta ativa, agrupa mensagens `pending`/`sent` por dispositivo, conecta, envia em ordem e espera um ACK por mensagem. Para áudio, o receptor grava em arquivo temporário, valida sequência, tamanho e SHA-256, move para o arquivo final e persiste os metadados antes de confirmar. Se a conexão ou o ACK falhar, o estado é mantido para nova tentativa; o UUID permite deduplicar retransmissões e reenviar o ACK sem duplicar o histórico. A tela carrega o histórico do SQLite e atualiza mensagens/estados por broadcasts internos do serviço. Mensagens recebidas persistidas geram uma notificação que abre a conversa correspondente; notificações requerem a permissão do Android quando aplicável.

Os tipos de áudio são uma extensão aditiva do protocolo v1: mensagens de texto continuam compatíveis, mas ambos os aparelhos precisam de uma versão do Blue Chat que reconheça a extensão para enviar/receber áudio.

## Plano de implementação

1. **Fundação do app — concluída**
   - Criar a interface da lista e a tela-base de conversa.
   - Restringir a lista aos dispositivos pareados.
   - Solicitar as permissões Bluetooth em tempo de execução quando exigidas.
   - Preparar o serviço em primeiro plano e uma notificação visível.
   - Criar o esquema inicial SQLite para conversas e mensagens.
2. **Fechar a especificação do protocolo binário — concluída**
   - Definir versão, tipos, UTF-8, enquadramento de bytes, limite de payload, UUID e ACK/erro.
   - Implementar e testar serialização/deserialização, incluindo quadros incompletos e leituras parciais.
3. **Implementar o transporte RFCOMM — primeira etapa concluída**
   - Definir UUID do serviço e os papéis de conexão/escuta.
   - Abrir e aceitar conexões RFCOMM seguras para dispositivos pareados.
   - Tratar desconexão, cancelamento, timeout e encerramento do socket sem bloquear a interface.
4. **Enviar e receber texto — implementação inicial concluída**
   - Enfileirar mensagens pela tela e mostrar o histórico e os estados de entrega.
   - Atualizar a conversa quando o serviço grava mensagens recebidas ou confirma entregas.
5. **Confiabilidade**
   - Definir backoff e limites de tentativas, além da política para mensagens que não podem ser entregues.
   - Resolver conflitos de conexão simultânea e exercitar recuperação do estado após encerramento do processo.
6. **Segurança e permissões**
   - Revisar autenticação entre dispositivos, privacidade dos dados locais e permissões por versão do Android.
   - Definir limites contra mensagens excessivas ou malformadas e uma estratégia de proteção criptográfica.
7. **Validação**
   - Cobrir protocolo e persistência com testes.
   - Testar conexões e transferências em aparelhos físicos de diferentes versões Android.
   - Verificar consumo, reconexão, modo de economia de bateria e comportamento do serviço.
8. **Áudio — implementação inicial concluída**
   - Gravar/reproduzir AAC em aparelho físico.
   - Enfileirar o envio de forma explícita e transferir em blocos com validação e recuperação por retransmissão.
   - Validar a transferência em dois aparelhos físicos e a recuperação após interrupção.

## Observações

- Um serviço em primeiro plano aumenta a prioridade do processo, mas não garante execução permanente nem entrega Bluetooth.
- Para receber mensagens, o Blue Chat precisa estar ativo no aparelho destinatário e a escuta RFCOMM precisa estar disponível.
- O envio atual é serial por dispositivo; conflitos de conexão simultânea, disponibilidade em segundo plano e consumo precisam ser validados em aparelhos físicos.
- As gravações ficam em armazenamento privado como arquivos `.m4a` com AAC mono a 16 kHz/24 kbit/s. Permanecem locais até a pessoa selecionar **Enviar**; ambos os aparelhos precisam estar com o app ativo e compatível com a extensão de áudio.
- Migrações SQLite deverão ser adicionadas sempre que o modelo evoluir.