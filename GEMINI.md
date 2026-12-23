# Diretrizes do Ecossistema MK8

O mesmo texto vale nos quatro projetos; ao mudá-lo, atualize os quatro.

| Projeto | O que é |
|---|---|
| **MK8** (`C:\Java\MK8`) | Núcleo open source, Apache 2.0 (JBang) |
| **mk8-plugins** (`C:\Java\mk8-plugins`) | Plugins `system`, `tools` e `agents`, e receitas (JBang) |
| **mk8-tools** (`C:\Java\mk8-tools`) | Site e registro de plugins, https://mk8.tools (Maven) |
| **mk8-enterprise** (`C:\Java\mk8-enterprise`) | Extensões comerciais, repositório privado, sem fork do núcleo (JBang) |

## 1. Princípios

- **KISS e DRY.** A solução mais simples que resolve, sem lógica repetida. Antes de criar algo, procure o que já existe e estenda.
- **Evolutivo.** Passos pequenos e compatíveis com o que já está instalado, nunca reescrita geral.
- **Desacoplamento máximo**, entre plugins e deles com o núcleo. Plugins conversam só pelo barramento; um não conhece o domínio nem os arquivos do outro.
- **Núcleo protegido.** Recurso novo entra por interceptor novo, também desacoplado (ligado por `MK8_EXTRA_SOURCES` / `MK8_EXTRA_INTERCEPTORS` quando vem de fora do MK8). Alterar uma classe existente do núcleo só para corrigir bug, e com confirmação do usuário após explicar motivo e impacto.
- **Nada hardcoded.** Parâmetros, prompts, modelos, endereços e chaves são configuráveis. No código, só padrões técnicos seguros.
- **Falha segura.** Configuração de segurança ou de limite ausente ou inválida nunca vira "sem limite": o sistema recusa e diz qual valor corrigir.
- **Plugins declaram o que usam.** Toda variável lida, inclusive por classe compartilhada, consta no `plugin.json`.

## 2. Antes de codificar

1. Leia o código, os commits recentes e a documentação do que será alterado.
2. Avalie o impacto nos quatro projetos, mesmo que só um mude.
3. Apresente o plano: classes afetadas, o que muda, riscos e como será testado. **Espere a aprovação.**
4. Crie um branch a partir da `main` atualizada em cada projeto que será alterado.

## 3. Testes

### 3.1 Regras

- **Bug corrigido ganha teste** que falha antes da correção e passa depois.
- **Teste também o que deve ser recusado:** valor inválido, arquivo ausente ou corrompido, acesso sem permissão, reinício no meio.
- **Teste pelo caminho real.** Iniciar um plugin direto não prova que ele inicia pelo Boot.
- **Estenda o teste existente** em vez de criar outro parecido.
- **Falhou, parou.** Encontre a causa; não repita até passar nem afrouxe o teste. Se é intermitente, também é defeito.
- **Mudou o código depois do teste, teste de novo.** Só vale o resultado do código final.
- **Isole.** Use pasta temporária, portas próprias e credenciais descartáveis, nunca dados ou segredos reais.

### 3.2 Níveis, nesta ordem

| Nível | O que prova | Quando |
|---|---|---|
| **1. Unitário** | Uma classe ou regra isolada, com barramento falso | Sempre |
| **2. Integração** | As peças juntas: kernel real, plugins, banco, HTTP | Sempre |
| **3. Bancada** | Os quatro projetos juntos, de ponta a ponta | Sempre |
| **4. Smoke** | Tudo compila, inicia e as demos rodam | Sempre, por último |
| **5. Implantação** | Imagem Docker sem rede e chart Helm em cluster descartável | Ao mudar `deploy/`, a partida do sistema, variáveis ou plugins que vão na imagem |

### 3.3 Comandos, na ordem de dependência

| Projeto | Comando |
|---|---|
| **MK8** | `jbang tests/Setup.java`, depois cada `tests/*Tests.java` |
| **mk8-plugins** | `jbang scripts/Test.java --mk8 ../MK8` |
| **mk8-tools** | `mvn -B test`; se mexer no banco, também com Postgres, indicado em `MK8_TEST_DATABASE_URL` (sem ela, esses testes são pulados) |
| **mk8-enterprise** | `jbang tests/EnterpriseTests.java` e `jbang tests/HardeningTests.java` |
| **Bancada** | `jbang tests/bench/BenchRunner.java`, no mk8-enterprise, com os quatro projetos lado a lado; ela liga e desliga o servidor sozinha |
| **Smoke** | `jbang tests/Smoke.java`, no MK8 |

### 3.4 Cuidados com a máquina

- Antes da bancada e do Smoke, confirme que nenhum Kiwi ou kernel está rodando. Se houver, peça ao usuário para parar.
- Não rode vários processos JBang pesados ao mesmo tempo: eles colidem no cache.
- Encerre e apague só o que você mesmo criou.

## 4. Documentação

Com tudo passando, e antes do commit:

1. Atualize README, manuais (pt e en) e exemplos afetados.
2. **Execute os comandos documentados.** Comando que não roda é defeito.
3. O que ainda é plano fica marcado como **não implementado**.
4. Ajuste as versões dos plugins, receitas e do projeto que mudaram.

## 5. Git

1. Revise o diff e adicione os arquivos **pelo nome**. Nunca inclua segredos nem arquivos do usuário que não fazem parte da mudança.
2. Commit com mensagem que explique o motivo.
3. Push do branch, merge na `main` e push da `main`.
4. Confira o CI do projeto (os quatro têm). Se falhar, a tarefa não terminou. Ele não substitui os testes locais: roda depois do push.
5. Apague o branch, local e remoto.

**Atenção:** o push na `main` do **mk8-tools** coloca a nova versão do **site** no ar automaticamente. Ele não publica plugins nem receitas (veja a seção 6).

## 6. Publicação de plugins e receitas

O push no mk8-plugins só atualiza o GitHub. Para chegar ao https://mk8.tools, é preciso publicar:

1. Só com autorização do usuário, depois do merge e dos testes.
2. Simule antes: `jbang scripts/Publish.java --plugin <id> --dry-run` (ou `--recipe <nome>`).
3. Publique com o mesmo comando, trocando `--dry-run` por `--token-file <arquivo>`. O token nunca aparece no comando, no código nem no commit.
4. Confira no site a versão publicada e instale a partir dele.

- Versão publicada não muda: correção é versão nova.
- Ordem: plugins, receitas e, por último, o lançamento do núcleo.
- O **mk8-enterprise** fica só no GitHub, até decisão em contrário.

## 7. Relato final

- O que mudou, em qual projeto, e o resultado de cada teste.
- O que **não** foi testado, as limitações e os defeitos encontrados fora do escopo.
- O que o usuário precisa fazer nas instalações dele.
- Erros próprios são ditos com clareza, com o efeito que tiveram.

## Pronto quando

- [ ] Plano aprovado e branch criado
- [ ] Impacto conferido nos quatro projetos
- [ ] Testes unitários, de integração, bancada e Smoke sem falhas no código final
- [ ] Docker e Helm testados, se aplicável
- [ ] Documentação atualizada e comandos executados
- [ ] Commit, push, merge, CI conferido e branch apagado
- [ ] Relato final entregue
