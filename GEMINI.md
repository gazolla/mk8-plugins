# Diretrizes do Ecossistema MK8

Estas regras aplicam-se a todas as intervenções nos quatro projetos do framework:
- **MK8** (`C:\Java\MK8`) — núcleo do framework OSS Apache 2.0 (JBang)
- **MK8-plugins** (`C:\Java\mk8-plugins`) — repositório versionável (GitHub) dos plugins (`system`, `tools` e `agents`) e receitas criados pela equipe MK8 (JBang)
- **MK8-tools** (`C:\Java\mk8-tools`) — site/serviço onde as instâncias de MK8 se conectam para ler e gravar plugins (públicos e Private Registry Enterprise), podendo hospedar também plugins de terceiros (Maven)
- **MK8-enterprise** (`C:\Java\mk8-enterprise`) — repositório privado (licença comercial, **sem fork do MK8**) com interceptors comerciais acoplados via `MK8_EXTRA_SOURCES`, licença offline Ed25519, plugins/receitas Enterprise e empacotamento corporativo (JBang)

## 1. Princípios de Design e Arquitetura

- **KISS e DRY**: Mantenha soluções simples, diretas e sem duplicação desnecessária de lógica.
- **Abordagem Evolutiva**: Prefira mudanças incrementais, seguras e retrocompatíveis em vez de reescritas disruptivas.
- **Desacoplamento Máximo**:
  - Preserve o maior desacoplamento possível entre os plugins (`system`, `tools` e `agents`).
  - Preserve o maior desacoplamento possível entre qualquer plugin/ferramenta/extensão Enterprise e o núcleo (`MK8`).
- **Proteção ao Núcleo (`MK8`)**:
  - Evite alterar classes existentes do núcleo do `MK8` (especialmente `Kernel.java`).
  - Para novas capacidades ou extensões (OSS ou Enterprise), prefira criar novos **interceptors** acoplados dinamicamente via `MK8_EXTRA_SOURCES` / `MK8_EXTRA_INTERCEPTORS` mantendo desacoplamento máximo.
  - **Confirmação obrigatória**: Antes de editar qualquer classe existente do núcleo `MK8` (inclusive para correção de bugs), peça confirmação explícita ao usuário explicando o motivo e o impacto.
- **Zero Hardcoding (Parâmetros e Prompts Dinâmicos)**:
  - Todos os parâmetros de negócio, prompts, nomes de modelos, chaves públicas e endpoints devem ser **dinâmicos** (configuráveis/injetáveis) — nunca hardcoded no código.
  - Apenas **defaults técnicos seguros** (fallbacks operacionais) são permitidos quando necessário.
- **Compatibilidade entre Subprojetos**:
  - Mantenha compatibilidade entre todos os subprojetos.
  - Sempre verifique o impacto de qualquer mudança nos quatro repositórios (`MK8`, `mk8-plugins`, `mk8-tools` e `mk8-enterprise`).

## 2. Fluxo Obrigatório para Qualquer Intervenção no Código

Para toda e qualquer alteração de código, siga rigorosamente esta sequência nos repositórios afetados:

1. **Criar branch**: Crie uma nova branch a partir da `main` em cada repositório que será alterado (nunca commite direto na `main`).
2. **Implementar e validar impacto cruzado**: Aplique as alterações necessárias em `MK8`, `mk8-plugins`, `mk8-tools` e/ou `mk8-enterprise`, verificando o impacto nos quatro projetos.
3. **Executar testes e smoke tests na ordem de dependência (`MK8` → `mk8-plugins` → `mk8-tools` → `mk8-enterprise`)**:
   - **MK8**: suíte de testes em `tests/` e smoke (`tests/Smoke.java`) via JBang.
   - **mk8-plugins**: testes e verificação em `scripts/Test.java`, `scripts/StagedVerify.java` e `tests/` via JBang.
   - **mk8-tools**: build/instalação e testes via Maven (`pom.xml`).
   - **mk8-enterprise**: suíte `tests/EnterpriseTests.java` e verificações via JBang contra o `MK8` Core.
   - Não avance enquanto houver qualquer falha.
4. **Atualizar documentação**: Com todos os testes e smoke tests aprovados, atualize a documentação correspondente (`README.md`, `docs/`, etc.).
5. **Finalizar no Git (CLI)**:
   - Faça `commit` das alterações na branch.
   - Faça `push` da branch para o remoto (quando houver remoto configurado).
   - Faça `merge` local para a `main` (`git checkout main && git merge ...`) e `push origin main`.
   - Delete a branch **local e remota** após o merge concluído.
