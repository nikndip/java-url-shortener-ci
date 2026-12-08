# CI/CD: от коммита до Linux-сервера

Workflow — [`.github/workflows/ci-cd.yml`](../.github/workflows/ci-cd.yml). Он проверяет Java-приложение, тестирует Docker-образ через API, публикует его в GitHub Container Registry (GHCR) и при включённом deploy развёртывает опубликованный образ через Ansible. Назначение environment — учебный `staging`.

Описание ниже объясняет механизм. Результат конкретного выполнения подтверждается только его логами и артефактами. Текущие проверенные и непроверенные пункты вынесены в [acceptance.md](acceptance.md).

Основной вариант staging — [ограниченный deploy на общем Linux-сервере](shared-host.md). Необязательная альтернатива — [отдельная Ubuntu VM в Hyper-V и доступ из GitHub Actions через Tailscale OIDC](local-vm.md).

## Когда запускается workflow

| Событие | Проверки и образ | Публикация | Deploy |
| --- | --- | --- | --- |
| Pull request в `main` | Все проверки, сборка и E2E контейнера | Нет | Нет |
| Push в `main` | Все проверки, сборка и E2E контейнера | GHCR, затем скачивание по digest и повторный E2E | Если variable `DEPLOY_ENABLED=true` |
| Push тега `v*` | Все проверки, сборка и E2E контейнера | GHCR и ZIP в GitHub Release | Нет |
| Ручной запуск, `deploy=false` | Все проверки, сборка и E2E контейнера | GHCR, затем скачивание по digest и повторный E2E | Нет |
| Ручной запуск из `main`, `deploy=true` | Все проверки, сборка и E2E контейнера | GHCR, затем скачивание по digest и повторный E2E | Да; отсутствие обязательной конфигурации завершает job ошибкой |

Обычный push в другую ветку workflow не запускает; для проверки используйте pull request в `main`. Во вкладке **Actions → CI/CD → Run workflow** выберите ветку и значение `deploy`. Ручное развёртывание разрешено для `main`: запрос `deploy=true` из другой ветки завершает `build` ошибкой и блокирует продолжение.

## Jobs и условия продолжения

Сразу после checkout параллельно выполняются `build`, `sast`, `sca` и `secrets`. Job `container` зависит от успеха всех четырёх. Ошибка теста, Checkstyle или security-проверки блокирует сборку и публикацию контейнера. Ошибка инструментов и недоступность их источников данных также не считаются успешной проверкой.

| Job | Что делает | Артефакт |
| --- | --- | --- |
| `build` | Temurin 21, Maven cache, `mvn --batch-mode --no-transfer-progress verify`, Python unit-тесты SSH-настроек и отчётов; JAR и ZIP с конфигурацией | `test-reports`, `java-url-shortener` |
| `sast` | Статический анализ исходников Semgrep 1.188.0 | `security-sast` |
| `sca` | CycloneDX Maven Plugin 2.9.3 создаёт SBOM с тестовыми зависимостями; Trivy 0.77.0 ищет уязвимости в этом SBOM | `security-sca` |
| `secrets` | Gitleaks 8.30.1 проверяет полную Git-историю; значения находок скрыты | `security-secrets` |
| `container` | Собирает и загружает `linux/amd64` image в Docker runner, запускает E2E именно этого image и только затем делает `docker push` без повторной сборки вне PR | `container-e2e` |
| `verify-container` | На новом runner скачивает опубликованный образ по digest и повторяет проверку | `docker-verification` |
| `publish` | Для `v*` после успешной проверки скачанного контейнера размещает ZIP в GitHub Release | ZIP в Release |
| `deploy` | Через SSH и Ansible развёртывает образ по digest, повторяет playbook и проверяет результат | `deploy-evidence` |

Отчёты и логи загружаются также при ошибке соответствующего шага, если успели сформироваться. При раннем отказе, например checkout или установке инструмента, отчёта сканера может не быть: смотрите лог job. Скачивание артефакта само по себе не означает успешную проверку.

Публикация и deploy используют разные разрешения: `GITHUB_TOKEN` получает `packages: write` только там, где нужен push в GHCR; проверке скачивания достаточно `packages: read`. Workflow не требует отдельный PAT для публикации. SSH-ключ нужен только job развёртывания.

## Как трактуются security-проверки

Контейнеры трёх security-сканеров закреплены по версии и digest; внешние action закреплены по SHA. Для правил Semgrep и базы Trivy требуется сеть.

SAST — статический поиск потенциально опасных конструкций в исходном коде. Semgrep работает с `--error --strict`: находки и ошибки проверки останавливают job. Используется загружаемый публичный набор Java-правил `p/java`; проверяются исходники приложения и тестов. Версия движка закреплена, набор правил может обновляться между запусками. Отсутствие находок не является доказательством отсутствия всех уязвимостей.

SCA — проверка известных уязвимостей зависимостей. CycloneDX включает прямые, транзитивные и тестовые зависимости в SBOM 1.6. Trivy завершает job ошибкой при `HIGH` или `CRITICAL`; уязвимости без готового исправления также учитываются. Отчёт и SBOM сохраняются вместе, чтобы было видно, какие компоненты проверялись. Обновление базы уязвимостей может изменить результат при неизменном коде.

Gitleaks проверяет полную историю (`fetch-depth: 0`, `--log-opts=--all`) и текущие файлы. Находка завершает job ошибкой, значения маскируются через `--redact=100`. Маскирование отчёта не отменяет необходимость отозвать реально раскрытый ключ: удаление строки из текущей версии не удаляет её из истории. Работа сканеров не требует отдельного SaaS-ключа.

## Что проверяют тесты

JUnit покрывает квоты, TTL, владельцев, CLI и конфигурацию. `FileLinkRepositoryTest` использует настоящий временный файл: проверяются запись, восстановление и блокировка файлового хранилища. `ShortenerHttpServerTest` обращается к настоящему HTTP-серверу по локальному сетевому соединению. В проекте нет отдельной базы данных, брокера или другого внешнего сервиса, поэтому отдельный контейнер БД для интеграционных тестов не нужен. Эти тесты входят в `mvn verify`.

После Maven job `build` выполняет `python3 -m unittest discover -s tests -p 'test_*.py' -v`. Python-тесты проверяют валидацию SSH inventory, строгую проверку host key, маскирование чувствительных значений и обработку Ansible recap, включая отказ при неидемпотентном повторе. Их результат виден в логе job; `test-reports` содержит JUnit/Checkstyle-отчёты.

Контейнерный сценарий [`scripts/docker-smoke.sh`](../scripts/docker-smoke.sh) проверяет состав runtime и CLI, затем запускает полезный E2E через публичный API:

1. Ожидает `GET /health` → `200`.
2. Создаёт ссылку через `POST /api/links` с лимитом `2`, проверяет `201`, поля JSON и `Location`.
3. Выполняет GET короткой ссылки и проверяет `302` с исходным адресом.
4. Перезапускает контейнер с тем же томом.
5. Проверяет второй `302`, затем `410` при исчерпанной квоте.

Тест не следует перенаправлению на внешний сайт: он проверяет HTTP-код и заголовок `Location` сервиса. Перезапуск подтверждает сохранность ссылки и уже израсходованной квоты. Временный контейнер и том удаляются после теста. Проверка не расходует данные рабочего сервера.

## Образ и версии

[`Dockerfile`](../Dockerfile) содержит стадии build и runtime. Maven/JDK собирают и тестируют проект; в JRE-стадию попадают JAR и `shortener.properties`. Runtime запускается от UID 10001, не содержит Maven, `javac`, `pom.xml` и исходников приложения. Базовые образы закреплены по digest. CI дополнительно проверяет эти свойства запуском контейнера.

Образ получает `sha-<полный SHA коммита>`, для `v*` — также тег версии. `latest` назначается только сборке основной ветки и не является единственным идентификатором. Для проверки и deploy workflow передаёт `ghcr.io/nikndip/java-url-shortener-ci@sha256:…`: digest указывает точное опубликованное содержимое и не меняется вместе с тегом.

После успешной публикации откройте [GHCR package](https://github.com/nikndip/java-url-shortener-ci/pkgs/container/java-url-shortener-ci), выберите версию и скопируйте digest. Пример для PowerShell:

```powershell
$image = 'ghcr.io/nikndip/java-url-shortener-ci@sha256:<digest из успешного запуска>'
docker pull $image
docker run --rm -p 127.0.0.1:8080:8080 --mount type=volume,source=shortener-data,target=/app/data $image
curl.exe -i http://localhost:8080/health
```

Вместо digest для ручной загрузки можно использовать опубликованный `:sha-<полный SHA>` или `:v1.0.0`, если такой тег уже создан. Команды для `latest` и CLI есть в [README](../README.md#docker). CI публикует `linux/amd64`; для другой архитектуры нужна поддержка соответствующей эмуляции.

По умолчанию новый GHCR package может быть закрытым. Для учебного сервера используйте публичную видимость package; она позволяет серверу скачивать image без сохранения registry-токена. Если package закрыт, локально необходим `docker login ghcr.io`; настройка закрытого registry на сервере в эту конфигурацию не входит. В GitHub пакет открывается через **Package settings → Change visibility → Public**.

ZIP скачивается со страницы успешного Actions run из артефакта `java-url-shortener`. Распакуйте внешний архив артефакта, затем `java-url-shortener.zip`. Внутри — JAR и properties; запуск на Java 21: `java -jar java-url-shortener.jar`. Для тега `v*` этот же ZIP доступен в **Releases**.

## Настройка GitHub для SSH

В репозитории создайте environment **Settings → Environments → New environment → staging**. Добавьте secrets в environment `staging`. Значения не записываются в YAML и Git; временный inventory на runner удаляется после job.

| Secret | Значение |
| --- | --- |
| `SSH_HOST` | IP или DNS-имя удалённого Linux-сервера |
| `SSH_USER` | Пользователь SSH |
| `SSH_PRIVATE_KEY` | Полный закрытый ключ отдельной пары для staging; на общем сервере публичный ключ допускается только с `restrict,command=...`, как в [shared-host.md](shared-host.md) |
| `SSH_KNOWN_HOSTS` | Проверенная запись OpenSSH `known_hosts` для адреса и порта сервера |

Получите fingerprint сервера у администратора или через доверенную консоль. Затем сравните его с собранным публичным host key и только после сравнения добавьте строку в secret. Например, на Linux/WSL:

```bash
ssh-keyscan -p 22 server.example.org > known_hosts.candidate
ssh-keygen -lf known_hosts.candidate
```

Сам по себе `ssh-keyscan` не подтверждает подлинность сервера. Имя в записи должно совпадать с `SSH_HOST`. Общий сервер использует TCP/22. Только для отдельной VM можно задать дополнительный secret `SSH_PORT`; для нестандартного порта запись обычно содержит `[server.example.org]:2222`. Workflow включает строгую проверку host key, поэтому неверный или изменившийся ключ останавливает SSH-подключение. Причину изменения нужно проверить перед заменой secret.

В **Settings → Secrets and variables → Actions → Variables** добавьте repository variables. Это **Variables**, а не secrets. Для `DEPLOY_ENABLED` нужен уровень репозитория: значение участвует в условии запуска job до доступа к environment `staging`.

| Variable | Значение |
| --- | --- |
| `DEPLOY_ACCESS` | `restricted` для общего сервера; выбирает `deploy-shared.yml` и `verify-shared.yml` |
| `SHORTENER_BASE_URL` | Для отдельной VM: корневой HTTP(S)-адрес; по умолчанию `http://localhost:8080/`. В restricted-варианте адрес фиксирован helper-скриптом |
| `DEPLOY_ENABLED` | Строка `true`, если каждый успешный push в `main` должен запускать deploy |

Публичный адрес не является секретом. Он определяет ссылки, возвращаемые API, и не открывает сетевой порт. Для использования с другого компьютера укажите доступный адрес сервера: значение `localhost` у клиента указывает на самого клиента. Обратный прокси, DNS и HTTPS настраиваются отдельно.

Если автоматический deploy выключен и ручной input равен `false`, job `deploy` пропускается. Если deploy явно запрошен, отсутствие обязательных SSH secrets приводит к ошибке; workflow не выдаёт пропуск за успешное развёртывание. Ошибка проверки опубликованного image блокирует deploy.

## Общий сервер и Ansible

При `DEPLOY_ACCESS=restricted` используются [`ansible/deploy-shared.yml`](../ansible/deploy-shared.yml) и [`ansible/verify-shared.yml`](../ansible/verify-shared.yml). Ansible controller остаётся на GitHub runner. Вместо загрузки модулей и выполнения произвольного shell на сервере playbooks вызывают штатный OpenSSH через `ansible.builtin.command` с `argv`. Отдельный ключ ограничен принудительной командой [`scripts/shortener-staging-ssh.py`](../scripts/shortener-staging-ssh.py): она принимает только `deploy ghcr.io/nikndip/java-url-shortener-ci@sha256:<digest>` и `verify`.

Helper управляет фиксированными контейнером, томом и отдельной сетью, проверяет их метку принадлежности, соблюдает лимиты ресурсов и выполняет проверку API с сервера. Сервис слушает `127.0.0.1:18081`; открывать публичный HTTP-порт для E2E не требуется. На общем сервере уже работают другие приложения; CI не получает полномочий для их изменения. Установка helper, ограничение ключа и точная очистка после демонстрации описаны в [shared-host.md](shared-host.md).

## Сервер и Ansible

Следующий прямой Ansible-вариант предназначен только для отдельной учебной VM. Он требует широких прав к Docker на этой VM и не применяется к общему серверу. Для необязательного подключения VM через Tailscale см. [local-vm.md](local-vm.md); для неё `DEPLOY_ACCESS` не задаётся, а `DEPLOY_NETWORK=tailscale` включает сетевой шаг.

Playbook [`ansible/deploy.yml`](../ansible/deploy.yml) управляет одним учебным Linux-сервером. На сервере заранее нужны:

- работающий Docker Engine с Linux-контейнерами и доступ к сети GHCR;
- Python 3 и Python-пакет `requests` для Ansible Docker-модулей;
- SSH-доступ пользователя, которому доступен Docker socket (например, через группу `docker`).

Playbook не устанавливает Docker и зависимости сервера. По умолчанию он работает без `become`; для сервера, где Docker разрешён только через sudo, заранее настройте беспарольный sudo и задайте `ansible_become: true` в своём inventory. Закрытый ключ передавайте через SSH-конфигурацию или `--private-key`, а не добавляйте в inventory.

В CI закреплены `ansible-core` 2.19.4 и коллекция `community.docker` 5.4.1; её зависимость `community.library_inventory_filtering_v1` также закреплена на 1.1.5 в [`ansible/requirements.yml`](../ansible/requirements.yml). Для локальной проверки playbooks использован `ansible-lint` 25.12.2; workflow его не устанавливает. Ansible controller — Linux runner GitHub Actions; для ручного запуска с Windows используйте Linux/WSL. Скопируйте [`inventory.example.yml`](../ansible/inventory.example.yml) в собственный файл вне репозитория и замените host/user. Группа называется `shortener`, сервер — `app`.

Команды ручного запуска с `ansible-core` 2.19.4:

```bash
python3 -m venv .venv-ansible
source .venv-ansible/bin/activate
python3 -m pip install ansible-core==2.19.4
ansible-galaxy collection install -r ansible/requirements.yml
export SHORTENER_IMAGE='ghcr.io/nikndip/java-url-shortener-ci@sha256:<реальный digest>'
export SHORTENER_BASE_URL='http://localhost:8080/'
ansible-playbook -i /path/to/private-inventory.yml ansible/deploy.yml --private-key ~/.ssh/shortener-deploy
ansible-playbook -i /path/to/private-inventory.yml ansible/deploy.yml --private-key ~/.ssh/shortener-deploy
ansible-playbook -i /path/to/private-inventory.yml ansible/verify.yml --private-key ~/.ssh/shortener-deploy
```

Переменная `SHORTENER_IMAGE` обязательна: playbook принимает только полный digest проекта в GHCR и отклоняет тег вроде `latest`. Можно передать `shortener_image` и `shortener_base_url` через `--extra-vars` вместо переменных среды. Другие параметры playbook:

| Параметр | По умолчанию | Назначение |
| --- | --- | --- |
| `shortener_host_bind` | `127.0.0.1` | Привязка опубликованного Docker-порта на сервере; также допускается `0.0.0.0` |
| `shortener_host_port` | `8080` | Порт сервера, который перенаправляется в контейнерный `8080` |
| `shortener_data_volume` | `shortener-data` | Именованный том с `/app/data` |

Контейнер называется `java-url-shortener`, работает от UID/GID `10001:10001`, имеет `restart_policy=unless-stopped`. Playbook сохраняет именованный том, скачивает отсутствующий digest, создаёт или обновляет контейнер и опрашивает `/health` с самого сервера до `200` и JSON `{"status":"ok"}`. Замена образа сохраняет том и ссылки; для доступа к одному файловому хранилищу запускается один контейнер.

По умолчанию порт доступен только на сервере. Для проверки с компьютера клиента без обратного прокси откройте отдельное SSH-соединение с туннелем:

```powershell
ssh -p 22 -L 18080:127.0.0.1:8080 user@server.example.org
```

Пока соединение открыто, запрос `curl.exe -i http://localhost:18080/health` обращается к удалённому сервису. API можно проверить по тому же туннелю командами из README, подставляя порт `18080`. Если `shortUrl` содержит другой публичный base URL, для теста запросите `/` плюс возвращённый `code` через туннель. Для прямого публичного доступа настройте обратный прокси либо явно поменяйте `shortener_host_bind` при ручном запуске и разрешите выбранный порт в сетевой конфигурации сервера.

## Идемпотентность и доказательства deploy

Идемпотентность означает повтор того же playbook с тем же digest и настройками без изменений инфраструктуры. Первый запуск создаёт ресурсы; второй должен завершиться с `changed=0` и `failed=0`. Автоматический deploy выполняется через [`scripts/prepare-deploy.py`](../scripts/prepare-deploy.py) и [`scripts/run-deploy.py`](../scripts/run-deploy.py). Первый скрипт создаёт временные SSH-файлы и inventory с `StrictHostKeyChecking=yes`; workflow удаляет их после deploy. Второй выбирает playbooks по `DEPLOY_ACCESS`, сохраняет результаты обоих запусков и проверяет повторный результат. В артефакт `deploy-evidence` входят `deploy-first.log`, `deploy-repeat.log`, `post-deploy-e2e.log` и `summary.json`; значения SSH secrets маскируются. Лог этапа появляется, только если его выполнение началось. Оба recap нужны как подтверждение; один удачный запуск не доказывает идемпотентность.

После двух развёртываний выбранный verify-playbook проверяет API с самого удалённого Linux-сервера: создаёт ссылку с лимитом `2`, получает два `302` с ожидаемым `Location`, затем `410`. В restricted-варианте это выполняет принудительный helper по команде `verify`; на отдельной VM используется [`ansible/verify.yml`](../ansible/verify.yml). Публичный порт для этого не нужен; внешний сайт не вызывается. Сценарий оставляет одну исчерпанную учебную ссылку в хранилище и не входит в recap проверки идемпотентности. SSH-туннель доступен оператору с отдельным административным доступом или на собственной VM; ограниченный CI-ключ не допускает forwarding.

Если SSH недоступен, host key неверен, образ закрыт/отсутствует, Docker недоступен, приложение не прошло health-check или повторный Ansible-прогон меняет ресурсы, deploy не считается успешным. Автоматический откат в этой учебной реализации не предусмотрен: смотрите `deploy-evidence`, исправьте причину и повторите запуск с нужным digest.

## Где искать результаты

Откройте [Actions](https://github.com/nikndip/java-url-shortener-ci/actions), выберите конкретный run и посмотрите состояние каждого job. Внизу страницы расположены **Artifacts**. Артефакты security нужны для просмотра найденных проблем, `test-reports` — для тестов, `container-e2e`/`docker-verification` — для сравнения проверенного до публикации и скачанного образа, `deploy-evidence` — для Ansible и повторного запуска.

Для отчёта сохраните URL run, SHA, image digest и скачанные артефакты. Сверяйте их между собой: локальный лог без SHA не подтверждает, что GitHub проверил или развернул тот же коммит. Пошаговая таблица фактической приёмки и границы будущего PDF находятся в [acceptance.md](acceptance.md).
