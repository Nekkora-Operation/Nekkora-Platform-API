# Procedimento: administradores internos do Nekkora Admin

NEKKORA-ADMIN-001, etapa E1. Migration 082 (identidade administrativa). Script: `ops/admin/admin-operador.sh`.

**Estado:** válido só em laboratório. A produção não está habilitada nesta missão: o script recusa rodar sem o container de laboratório, e a API de produção não recebe `NEKKORA_ADMIN`.

## Princípios
- **Único caminho:** criar, mudar permissões, desativar e recuperar administradores só acontece por este procedimento. A API e o aplicativo não cadastram ninguém e não têm rota para isso.
- **Separação dos clientes:** administradores não são usuários da Platform. O mesmo e-mail pode existir como cliente e como administrador, com senhas, fatores e sessões independentes.
- **Quem executa:** o executor roda o script com o papel do migrador (`migrador_nekkora`), que só tem `EXECUTE` nas funções `admin_op_*`. Não usa superusuário.
- **Registro:** cada ato exige executor, chamado e motivo (de 10 a 1000 caracteres). O banco grava tudo em `admin_events`, com fonte `procedimento` e o usuário do sistema operacional, e esse histórico não pode ser alterado nem apagado. O script grava ainda uma evidência por ato em `evidencias-admin/`, com o SHA-256 do arquivo.
- **Segredos:** nada de senha, segredo, token ou código de ativação em log, chamado ou evidência.

## Permissões (matriz D4)

| Permissão | Libera | Confirmação recente |
|---|---|---|
| `admin.metrics.read` | Visão geral | não |
| `admin.users.read` | Busca e ficha de usuário | não |
| `admin.licenses.read` | Consulta de licenças | não |
| `admin.licenses.write` | Conceder, renovar e encerrar licença | sim |
| `admin.access.password` | Iniciar recuperação de senha de cliente | sim |
| `admin.access.mfa` | Iniciar recuperação de MFA de cliente | sim |
| `admin.audit.read` | Auditoria administrativa | não |

Minha sessão (ver, encerrar, trocar a própria senha) vale para todo administrador. Na E1, só Minha sessão existe; as outras permissões passam a ter efeito nas etapas seguintes.

## Comandos
Defina o container do laboratório: `export NEKKORA_PG_CONTAINER=<container postgres do laboratório>`.

```
admin-operador.sh consultar         <e-mail>
admin-operador.sh provisionar       <e-mail> <nome> <permissões> <executor> <chamado> <motivo>
admin-operador.sh permissoes        <e-mail> <permissões> <executor> <chamado> <motivo>
admin-operador.sh desativar         <e-mail> <executor> <chamado> <motivo>
admin-operador.sh reemitir-ativacao <e-mail> <executor> <chamado> <motivo>
admin-operador.sh reativar-acesso   <e-mail> <executor> <chamado> <motivo>
```

As permissões são separadas por vírgula, por exemplo `admin.metrics.read,admin.audit.read`.

## 1. Provisionar
1. Confirme no chamado quem pediu, quem autorizou e quais permissões a pessoa precisa.
2. Rode `provisionar`. O script gera o **código de ativação** no seu terminal e o mostra uma única vez. O banco recebe só o SHA-256 do código.
3. Entregue o código à pessoa pelo canal combinado (D6). Nunca por e-mail nem no chamado. O código vale 24 horas e uma única vez.
4. A pessoa abre o Nekkora Admin e escolhe **Ativar acesso**. Ela informa o e-mail e o código, define a senha e cadastra o autenticador, recebendo então os 10 códigos de recuperação. A ativação termina pedindo um login normal.
5. Rode `consultar` e confira que a situação é "ativo" e o fator está "confirmado".

**Se o código venceu ou se perdeu antes da ativação:** rode `reemitir-ativacao`. O código anterior deixa de valer.

## 2. Mudar permissões
Rode `permissoes` com o conjunto completo desejado. As permissões retiradas ficam registradas como revogadas, e nada é apagado.

As permissões são lidas em cada chamada da sessão. Uma retirada vale na próxima ação do administrador, sem precisar de novo login.

## 3. Desativar
Rode `desativar`. O efeito é definitivo:
- na mesma transação, todas as sessões abertas são encerradas e os códigos de ativação pendentes são revogados;
- a próxima chamada do aplicativo recebe 401 e volta ao login, e o login passa a ser recusado.

Para a pessoa voltar, provisione **outra** identidade com o mesmo e-mail. A desativada fica no histórico.

## 4. Recuperação de emergência de um administrador
Use quando um administrador ativo perdeu o autenticador **e** os códigos de recuperação, ou quando o acesso dele pode ter sido comprometido.

**Se ele ainda tem um código de recuperação:** não use este procedimento. No login, ele escolhe "Usar código de recuperação" e entra numa sessão restrita, que só cadastra um novo autenticador (D5). Ao concluir, faz um novo login.

**Antes de executar:**
- confirme a identidade de quem pede por um canal já conhecido (não pelo canal do próprio pedido);
- registre no chamado quem confirmou e como.

**Execução:** rode `reativar-acesso`. Numa única transação, o banco:
1. encerra todas as sessões;
2. invalida o fator, os códigos de recuperação e a senha;
3. revoga as ativações pendentes;
4. emite um novo código de ativação.

O administrador volta à situação "provisionado" e refaz a ativação completa, com senha e autenticador novos.

**Garantias:**
- **Um único administrador basta:** o procedimento não depende de sessão administrativa aberta nem de outro administrador.
- **Sem senha compartilhada:** não existe conta de emergência nem senha fixa compartilhada.
- **Sem autoatendimento:** uma sessão que ainda não concluiu o MFA (de ativação ou restrita) não troca o próprio fator por outro caminho. A sessão completa também não troca o fator.

## 5. Conferências depois de cada ato
- `consultar <e-mail>` mostra situação, permissões, fator, sessões abertas e ativação pendente, sem hashes.
- No banco do laboratório, como migrador: `SELECT event_type, executor, ticket, occurred_at FROM admin_events WHERE admin_id = ...`.

## 6. Produção (futuro, fora desta missão)
- **Mesmo procedimento:** pelo migrador, via SSM, quando a habilitação de produção for aprovada (plano em `admin-001/PLANO-PRODUCAO.md`).
- **Pré-requisitos:** elevação da 082 em produção, `NEKKORA_ADMIN` e chaves próprias no Secrets Manager, e o script liberado para o container de produção.
- **Possível migração para a `nekkora-ops`:** quando o IdP corporativo e a CA operacional existirem, o caminho pode passar a usar o certificado de 15 minutos.
