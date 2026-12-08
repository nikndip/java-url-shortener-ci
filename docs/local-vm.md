# Локальная Ubuntu VM для deploy из GitHub Actions

Вариант без аренды сервера: отдельная Ubuntu VM в Hyper-V на Windows и временный GitHub-hosted runner соединяются через приватную сеть Tailscale. Ansible по обычному SSH развёртывает образ в Docker Engine этой VM. Проброс SSH через домашний роутер не требуется.

Состояние на 8 декабря 2026 года: Windows 11 Pro и Hyper-V доступны; VM ещё не создана, Tailscale не настроен, ожидается ручной вход пользователя. Multipass 1.16.4 не стал рабочим способом из-за ошибки пути с кириллицей. Запущенные ранее контейнеры Docker Desktop и WSL не подтверждают готовность отдельной VM. Учётные записи, GitHub secrets и сетевые политики пока не изменялись.

## Подготовить отдельный сервер

Создайте Ubuntu VM в Hyper-V с сетевым доступом в Интернет. Для учебного сервиса достаточно начать с 2 vCPU, 2 ГБ RAM и диска 20 ГБ, затем проверить доступную память и место. Пока выполняется deploy, Windows и VM должны работать, без сна. Порядок создания VM описан в [Microsoft Learn](https://learn.microsoft.com/en-us/windows-server/virtualization/hyper-v/get-started/create-a-virtual-machine-in-hyper-v).

Внутри VM заранее нужны OpenSSH Server, Python 3 с `requests` и собственный запущенный [Docker Engine для Ubuntu](https://docs.docker.com/engine/install/ubuntu/). Пользователь deploy должен входить по отдельному SSH-ключу и иметь доступ к `/var/run/docker.sock`. Проверяйте `docker info` именно в VM: подключение к Docker Desktop хоста не подходит. Подробные требования Ansible остаются в [cicd.md](cicd.md#сервер-и-ansible).

## Подключить VM к Tailscale

1. Пользователь вручную входит в [Tailscale admin console](https://login.tailscale.com/admin). Этот шаг требует его учётной записи; инструкция не создаёт аккаунт и не оформляет платную подписку.
2. В разделе **Access controls** определите `tag:ci` для временных runners и `tag:shortener-server` для VM. Для отдельного учебного tailnet пример политики ниже разрешает CI только TCP/22 сервера:

```json
{
  "tagOwners": {
    "tag:ci": ["autogroup:admin"],
    "tag:shortener-server": ["autogroup:admin"]
  },
  "grants": [
    {
      "src": ["tag:ci"],
      "dst": ["tag:shortener-server"],
      "ip": ["tcp:22"]
    }
  ]
}
```

В существующем tailnet согласуйте этот фрагмент с текущими правилами. Широкое разрешение вроде `* → *` продолжит давать доступ независимо от нового узкого grant. Владельцы тегов и протокол/порт задаются согласно [синтаксису policy](https://tailscale.com/docs/reference/syntax/policy-file#tag-owners) и [grants](https://tailscale.com/docs/reference/syntax/grants#network-layer-capabilities).

3. Установите Tailscale **в Ubuntu VM** по [официальной Linux-инструкции](https://tailscale.com/docs/install/linux). Подключите VM, откройте выданную ссылку авторизации вручную и назначьте серверный тег:

```bash
sudo tailscale up --advertise-tags=tag:shortener-server
tailscale ip -4
tailscale status
```

Сохраните Tailscale IPv4 VM для `SSH_HOST`. Если в tailnet включено одобрение устройств, одобрите VM в админ-консоли. Здесь используется OpenSSH с ключом, а Tailscale обеспечивает сеть; включать Tailscale SSH для playbook не требуется.

## Разрешить вход runner через OIDC

В Tailscale откройте **Trust credentials → Credential → OpenID Connect**. Создайте federated identity с параметрами ниже; это доверие к GitHub OIDC, а не постоянный OAuth client secret. [Порядок настройки Tailscale](https://tailscale.com/docs/features/workload-identity-federation#configure-federated-identities-in-the-admin-console).

| Поле | Значение |
| --- | --- |
| Issuer | GitHub Actions, URL `https://token.actions.githubusercontent.com` |
| Subject | `repo:nikndip@125221389/java-url-shortener-ci@1451363350:environment:staging` |
| Scope | **Keys → Auth Keys → Write** (`auth_keys`) |
| Tag | Только `tag:ci` |

У этого репозитория подтверждены создание 9 ноября 2026 года, owner ID `125221389` и repository ID `1451363350`. Для новых репозиториев GitHub использует subject с этими неизменяемыми ID. Часть `environment:staging` нужна, потому что job `deploy` объявляет этот environment. Если OIDC subject template вручную изменён, сначала сверяйте фактический `sub`; не заменяйте условие широким wildcard. [Формат GitHub OIDC](https://docs.github.com/en/actions/reference/security/oidc#immutable-subject-claims).

После создания скопируйте **Client ID** и **Audience**. Они не являются закрытым ключом, но workflow читает их из secrets с именами `TS_OAUTH_CLIENT_ID` и `TS_AUDIENCE`. Постоянные `TS_AUTHKEY` и `TS_OAUTH_SECRET` для этого варианта не нужны. Runner присоединяется как временное устройство с `tag:ci` и удаляется после job. [Tailscale GitHub Action с OIDC](https://tailscale.com/docs/integrations/github/github-action?tab=federated+oidc+identity).

## Настроить GitHub и запустить deploy

Сохраните SSH-настройки из [cicd.md](cicd.md#настройка-github-для-ssh), используя адрес VM из `tailscale ip -4`:

| Где | Имя | Значение |
| --- | --- | --- |
| Repository variable | `DEPLOY_NETWORK` | `tailscale` |
| Repository variable | `DEPLOY_ENABLED` | Пока `false`; для первого запуска используйте ручной `deploy=true` |
| Repository variable | `SHORTENER_BASE_URL` | `http://localhost:8080/` для проверки через SSH-туннель |
| Secret | `TS_OAUTH_CLIENT_ID` | Client ID созданной federated identity |
| Secret | `TS_AUDIENCE` | Audience этой identity |
| Secret | `SSH_HOST` | Tailscale IPv4 Ubuntu VM |
| Secret | `SSH_USER` | Пользователь внутри VM |
| Secret | `SSH_PORT` | `22` либо пустое значение для этого порта |
| Secret | `SSH_PRIVATE_KEY` | Закрытый deploy-ключ; публичный ключ заранее добавлен в VM |
| Secret | `SSH_KNOWN_HOSTS` | Проверенная host-key запись для Tailscale-адреса VM |

Fingerprint проверяйте через доверенную Hyper-V консоль VM командой `sudo ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub`, затем сравнивайте с записью для `SSH_KNOWN_HOSTS`. Смена адреса подключения требует соответствующего имени в known_hosts. Если серверный SSH использует иной порт, измените также `tcp:22` в grant.

При `DEPLOY_NETWORK=tailscale` job `deploy` перед SSH подключает runner через `tailscale/github-action@064b10558093f38325e838ddea35486bdc6b1d5c` (v4): inputs `oauth-client-id`, `audience`, `tags: tag:ci`, `ping: SSH_HOST`; job получает `id-token: write`. На закреплённой версии action эти inputs подтверждены [исходным action.yml](https://raw.githubusercontent.com/tailscale/github-action/064b10558093f38325e838ddea35486bdc6b1d5c/action.yml). Успешный Tailscale ping подтверждает доступность узла; SSH и Ansible отдельно проверяют TCP-доступ, ключи и приложение.

После создания VM, входа в Tailscale и сохранения настроек запустите **Actions → CI/CD → Run workflow → main → deploy=true**. Образ должен быть доступен VM в GHCR. Успех подтверждают `deploy-first.log`, `deploy-repeat.log` с `changed=0` и `post-deploy-e2e.log` в `deploy-evidence`, а не только присутствие VM в списке устройств. Фактический результат добавляется в [acceptance.md](acceptance.md) после запуска.

Приложение остаётся на loopback VM. Для просмотра с компьютера, уже подключённого к тому же tailnet и имеющего разрешение на SSH, используйте туннель `ssh -L 18080:127.0.0.1:8080 user@<Tailscale-IP-VM>`, затем `http://localhost:18080/health`. CI выполняет HTTP E2E внутри VM и не требует публичного порта 8080.
