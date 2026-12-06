# Leitura em voz alta por localização

Status: EM VALIDAÇÃO. A feature está registrada como `tts_location` em
`publisher/features.properties`, com `storeAllowed=false`.

## Comportamento

- Fora dos lugares cadastrados, o WA Keeper mantém a regra atual: lê somente
  quando há movimento ou quando o modo manual está ligado.
- Um lugar novo pode ser `Ler sempre` ou `Silencioso`.
- `Somente especiais` aparece como opção futura desabilitada; ainda não há
  seleção de entidades, contatos ou chats especiais.
- Cadastros antigos com `AUTO` aparecem como `modo geral` para compatibilidade;
  esse estado significa não impor uma regra naquele lugar.
- `Silencioso` impede a leitura automática mesmo durante movimento.
- `Sempre ler` permite a leitura automática mesmo parado.
- Se houver lugares sobrepostos, `Silencioso` vence; depois `Sempre ler`; em
  qualquer outro caso vale `Automático`.
- Dentro de uma cerca com `Sempre ler` ou `Silencioso`, o ícone de leitura da
  tela inicial mostra a autorização efetiva e a inverte para aquela mesma
  cerca. Assim, pode silenciar temporariamente a casa marcada para sempre ler,
  ou liberar temporariamente a leitura em um local silencioso.
- Essa inversão é vinculada à cerca GPS que estava ativa no toque. Movimento
  dentro da mesma cerca não a desarma. Na primeira avaliação de localização já
  fora dela, a inversão é descartada: passam a valer a programação da outra
  cerca encontrada ou, fora de todas as cercas, a regra de movimento/modo
  manual. Ao voltar depois, vale novamente o modo salvo do lugar nos Ajustes.
  Não há monitoramento contínuo de GPS nem alteração do modo salvo.
- Sem permissão ou sem uma última localização disponível, a decisão volta para
  o comportamento automático. A decisão não registra coordenadas, nomes ou
  conteúdo de mensagens.

## Configuração

Em Ajustes > Leitura por localização, **Adicionar localização atual** exige
permissão e fica bloqueado quando o aparelho já está dentro de um lugar
cadastrado. Para locais futuros, use **Adicionar ponto no mapa** e toque no
ponto desejado. O editor permite escolher nome, modo e raio entre 25 m e
1.000 m; **Editar** reabre o mesmo editor e **Excluir** remove o cadastro.

## Evidência

Enquanto a feature estiver em validação, o serviço emite no logcat a decisão
sanitizada `WAK-TtsLocation`, contendo apenas modo, resultado, quantidade de
lugares, disponibilidade de localização e estado de movimento/modo manual.
Não são registrados coordenadas, nomes de lugares, remetentes ou textos.

Validação automatizada:

- `bash scripts/build.sh --debug --only tts,tts_location --evidence=off`
- Testes da regra: fora do lugar, `Sempre ler`, e precedência de `Silencioso`.

Ainda falta validar no aparelho real: permissão, cadastro pela localização atual,
transição dentro/fora do raio e o comportamento real de áudio parado/em
movimento.
