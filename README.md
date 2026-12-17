# Rever para Android

Leitor de PDF com narração pelo TTS local do Android ou pelo Edge TTS online, e exportação de áudio em MP3. A versão 1.2.0 requer Android 14 ou posterior. A biblioteca, os parágrafos, o ponto de leitura, as categorias e os áudios ficam no armazenamento interno do aplicativo ou na pasta escolhida em **Dados e Armazenamento**. O Android exige uma cópia de trabalho interna para abrir PDFs e gerar áudio quando uma pasta externa é escolhida. Opções de desenvolvedor foram adicionadas para recursos pessoais de sincronização. A sincronização consulta o PC ao iniciar e abrir um PDF, verifica novidades a cada 60 segundos e envia mudanças de parágrafo ou biblioteca; um aparelho em reprodução tem prioridade sobre outro parado. Em **Opções de desenvolvedor**, PDFs, pontos de leitura, estatísticas e exceções de áudio podem ser ligados separadamente; uma opção desligada impede envio e recebimento do dado neste aparelho. A troca ocorre quando a mesma opção está ligada também no PC. Excluir um PDF por completo também o remove do outro aparelho quando ambos voltarem a se conectar e PDFs estiverem habilitados.

Em **Configurações → Narração → Motor**, escolha Android para gerar voz offline ou Edge TTS para usar vozes online. Edge TTS precisa de internet e envia o texto de cada trecho ao serviço de voz; a reprodução dos MP3s já gerados funciona offline. Cada motor mantém sua escolha de idioma e voz. O app inclui `edge-tts` 7.3.1 e usa o serviço de leitura em voz alta do Microsoft Edge, que pode mudar ou ficar indisponível sem aviso.

Em **Configurações → Relatórios de falha**, é possível salvar ou compartilhar os logs gerados após um fechamento inesperado. O Rever registra exceções Java e consulta os motivos de encerramento preservados pelo Android na próxima abertura. Quando disponível, o rastro de falha nativa acompanha o log em um arquivo `.pb`.

Na 1.1.2, um parágrafo com texto exatamente igual em mais de 15 posições do livro entra na lista interna de ignorados. A reprodução automática, a estimativa de duração e a exportação de áudio pulam essas ocorrências; ainda é possível tocar uma delas e reproduzi-la manualmente. Na horizontal, a visualização centraliza o parágrafo selecionado conforme a narração avança.
Uma correção da 1.1.2 processa a pesquisa em segundo plano, lendo as posições das letras por parágrafo para evitar carregar de uma vez o índice completo de um livro longo.
Os relatórios em **Configurações → Relatórios de falha** registram a pilha completa das exceções Java, dados de memória e a operação recente. Na pesquisa, registram a etapa, a página e o tamanho do termo, sem salvar o termo pesquisado. Quando o Android disponibiliza um rastro de encerramento, ele é salvo junto do relatório.

## Dados, backup e estatísticas

No leitor, selecione um parágrafo e use **Exceção** no painel direito para ignorá-lo na narração. A regra pode alcançar também trechos com o mesmo texto ou na mesma posição das páginas. **Lista de Exceções** mostra cada trecho afetado e permite liberá-lo individualmente pelo X.

Em **Configurações → Dados e Armazenamento**, escolha uma pasta pelo seletor do Android para guardar os dados principais. O Rever cria nela `Rever/dados` e sincroniza os arquivos com a cópia de trabalho interna. A pasta precisa permanecer acessível. O backup manual cria um ZIP com a biblioteca, os áudios, os arquivos temporários, as estatísticas e o cache. A restauração substitui os dados atuais depois de validar o ZIP. O backup automático fica em **Downloads/Rever/Backups**; a frequência padrão é 12 horas e pode ser alterada ou desligada. O agendamento do Android é aproximado.

**Estatísticas** conta páginas distintas visitadas, PDFs iniciados e completos, leitura com o app em primeiro plano e tela desbloqueada, e tempo em que o áudio efetivamente tocou. A conclusão ocorre ao visitar todas as páginas ou ouvir o último parágrafo. **Narração** reúne motor, idioma, voz e instalação de vozes locais.

## Biblioteca e leitura

- O painel esquerdo do leitor mostra busca de PDFs, capas e progresso de leitura. O ícone ao lado de **Biblioteca** abre a tela completa.
- O painel direito reúne **Capítulos** e **Ferramentas**. Toque em um capítulo do sumário interno para ir à sua página inicial.
- A lupa abre a busca no cabeçalho. As setas navegam por ocorrência, inclusive quando há várias na mesma página.
- Importe PDFs com texto extraível, organize-os em uma ou mais categorias e alterne entre grade e lista.
- Ordene por nome com números em ordem natural, data de adição, última leitura ou total de páginas.
- Selecione vários PDFs com um toque longo e atribua categorias pela ação **Adicionar categoria**. A aba **Padrão** mostra PDFs sem categoria.
- Crie, renomeie, exclua e reordene categorias em **Configurações → Categorias**. Ao importar dentro de uma categoria, o PDF já recebe essa categoria.
- Arraste a bolinha lateral para navegar pelas páginas, toque na cápsula para digitar uma página e use pinça para ampliar em torno dos dedos.
- A reprodução continua em segundo plano. O player permite pausas, velocidade, saltos e navegação por parágrafo ou página. Exportações completas e por intervalo geram MP3.

PDFs digitalizados sem texto extraível e PDFs protegidos por senha ainda não são aceitos.

## Atualizações

Ao abrir o app, ele consulta a [última Release pública do Rever para Android](https://github.com/MichelSavadim/Rever-for-Android/releases). Se houver versão mais nova, exibe aviso no aplicativo e uma notificação, caso a permissão de notificações tenha sido concedida. **Pular esta versão** silencia os avisos daquela versão; ela continua acessível em **Configurações → Mensagens**. Uma versão posterior volta a gerar aviso.

Ao escolher **Atualizar**, o Rever baixa o APK da Release, verifica o tamanho, o SHA-256 quando fornecido pelo GitHub, o identificador do app, o número da versão e a assinatura. Depois abre o instalador do Android, que pede a confirmação do usuário. O Android pode exigir a autorização **Instalar apps desconhecidos** para o Rever. A primeira abertura após a atualização mostra o changelog. Em **Sobre → O que há de novo**, ele continua acessível.

O APK precisa ter uma assinatura aceita pelo Android para atualizar uma instalação existente. A versão 1.0.0 contém uma **linhagem de rotação** da chave de depuração usada nas prévias para a chave permanente. Em Android 14, isso permite atualizar diretamente a prévia assinada por aquela chave e preservar os dados internos. A prévia instalada deve ser uma das compilações feitas com a mesma chave de depuração; se o Android rejeitar a atualização, **não desinstale a prévia**, pois os dados internos seriam apagados. A migração ainda precisa ser confirmada no aparelho do usuário.

## Compilar

Requer Android Studio, SDK Android API 36 e Build Tools 36.0.0. Na pasta do projeto:

```powershell
$env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat assembleDebug lintDebug
```

O APK de teste fica em `app/build/outputs/apk/debug/app-debug.apk` e é assinado com a chave de depuração. Para a versão estável, execute `tools/build-release.ps1`: o script gera o APK sem assinatura, assina com `signing/rever-release.jks` e incorpora `signing/debug-to-release.lineage`. A senha fica em `signing/release-password.dpapi`, protegida para o usuário Windows que criou a chave. O APK assinado sai em `app/build/outputs/apk/release/app-release.apk`.

**Guarde um backup de `signing/rever-release.jks`, `signing/debug-to-release.lineage` e da senha em um gerenciador de senhas independente.** Para ver a senha neste computador e anotá-la com segurança, execute `tools/show-release-password.ps1` em um terminal privado. O arquivo `.dpapi` só é recuperável neste perfil Windows; copiá-lo sozinho para outro computador não basta. Sem a chave e a senha originais, versões futuras não poderão atualizar a mesma instalação. A pasta `signing/` e os arquivos `.jks`/`.keystore` são ignorados pelo Git.

## Verificações antes da publicação

- Instalar a 1.0.0 no Android 14 e testar rolagem, pinça, rotação e seleção com `Vol 1.pdf` (195 páginas), além de um PDF maior que antes causava crash.
- Instalar a 1.0.0 **sobre a prévia, sem desinstalá-la**, e conferir se PDFs, posição de leitura, parágrafos, áudios, voz e tema foram preservados.
- Criar e reordenar categorias; atribuir e remover categorias de um e de vários PDFs; importar dentro de uma categoria; excluir uma categoria e conferir a aba **Padrão**.
- Publicar um APK de teste de versão superior em uma Release e confirmar consulta, pular versão, notificação, download, assinatura, instalação e changelog após atualizar.
- Confirmar que a chave de lançamento foi guardada em backup. Sem ela, versões futuras não conseguem atualizar a mesma instalação.

Nenhum commit ou publicação é feito pelo aplicativo ou por este procedimento de compilação.


## Pronúncia

Abra um PDF e toque em **Pronúncia** no painel dele. A tela mostra apenas as listas próprias ou herdadas desse PDF. Uma nova lista já fica associada ao PDF aberto. Cadastre uma regra por linha, como `hardware = rád uér`. Opcionalmente, marque categorias para compartilhar essa mesma lista e suas futuras alterações com os outros PDFs. Também é possível editar ou excluir a lista. As categorias são reconhecidas pelo mesmo nome nos dois aparelhos. As trocas respeitam palavras inteiras, ignoram maiúsculas/minúsculas e afetam somente o texto enviado à voz. Áudios antigos não são reutilizados quando as regras efetivas mudam; um trecho que já está tocando ou preparado pode terminar antes da mudança. Em Opções de desenvolvedor, **Pronúncia** habilita envio e recebimento quando ligada em ambos os aparelhos. Listas diferentes são mescladas; edições simultâneas na mesma lista usam a versão mais recente. PDFs e categorias continuam sendo administrados em cada biblioteca.
