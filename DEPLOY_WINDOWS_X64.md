# mssqlapi на Windows Server с Temurin 17 x64

Инструкция для версии репозитория `a7f8098`, Microsoft JDBC Driver 12.10.1 и Windows x64 (Intel/AMD). Примеры команд для PowerShell. Каталог установки в примерах — `C:\Services\mssqlapi`.

## 1. Что положить в lib

| Файл | Откуда взять |
|---|---|
| `lib\mssql-jdbc-12.10.1.jre11.jar` | Скопировать из репозитория. Это вариант для Java 11 и выше, включая 17. |
| `lib\mssql-jdbc_auth-12.10.1.x64.dll` | [Скачать DLL с Maven Central](https://repo.maven.apache.org/maven2/com/microsoft/sqlserver/mssql-jdbc_auth/12.10.1.x64/mssql-jdbc_auth-12.10.1.x64.dll). |

Старая x86 DLL может остаться в репозитории для прежнего сервера. Приложение берёт JAR и DLL по путям из XML относительно каталога этого XML. Имя DLL должно совпадать с именем, которое запрашивает драйвер. Настраивать PATH, java.library.path или копировать DLL в System32 не требуется.

## 2. Сборка или готовый JAR

Для переноса существующей версии можно сразу взять `out\artifacts\mssqlapi\mssqlapi.jar`. Все его классы имеют major version 61 (Java 17). Разрядность JVM на формат этого JAR не влияет.

Для сборки изменённых исходников открыть PowerShell в корне проекта на машине с полным JDK 17. Проверить, что команды указывают на нужный JDK. Скрипт пересоздаёт каталог `build`.

```powershell
Get-Command java.exe,javac.exe | Select-Object Name,Source
java -version
javac -version
java Build.java
if ($LASTEXITCODE -ne 0) { throw 'Ошибка сборки mssqlapi' }
Get-Item .\build\mssqlapi.jar
```

`Build.java` компилирует с `--release 17` и упаковывает Main-Class из манифеста. Maven, IDE и JDBC-библиотеки для компиляции не требуются. Готовый JAR можно перенести на сервер с Java 17 x64 без компилятора.

## 3. Подготовка новой установки

Пример из корня проекта после сборки. Если используется готовый JAR, в первой строке указать `.\out\artifacts\mssqlapi\mssqlapi.jar`. При обновлении существующей службы сохранить её рабочий XML.

```powershell
$jar = '.\build\mssqlapi.jar'
$app = 'C:\Services\mssqlapi'
New-Item -ItemType Directory -Force "$app\lib","$app\logs" | Out-Null
Copy-Item $jar "$app\mssqlapi.jar"
Copy-Item .\mssqlapi.xml "$app\mssqlapi.xml"
Copy-Item .\lib\mssql-jdbc-12.10.1.jre11.jar "$app\lib\"
$dll = 'mssql-jdbc_auth-12.10.1.x64.dll'
Invoke-WebRequest -UseBasicParsing "https://repo.maven.apache.org/maven2/com/microsoft/sqlserver/mssql-jdbc_auth/12.10.1.x64/$dll" -OutFile "$app\lib\$dll"
```

Для изолированного сервера загрузить DLL на рабочей машине и перенести в тот же каталог. В установленном `mssqlapi.xml` заменить значение `authDll`. Пример секции для локального SQL Server:

```xml
<database host="localhost" port="1433" name="master"
          driverJar="lib/mssql-jdbc-12.10.1.jre11.jar"
          authDll="lib/mssql-jdbc_auth-12.10.1.x64.dll"/>
```

Указать фактический TCP-порт, базу, SQL для маршрутов и разрешённые IP и CN клиентов. Удалить ненужные тестовые маршруты из конфигурации сервера. Для TLS в штатном примере используются `Windows-MY-LOCALMACHINE` и `Windows-ROOT-LOCALMACHINE`. Указать alias серверного сертификата с закрытым ключом, установить цепочки доверия. Имя или IP сервера в URL клиента должно входить в SAN сертификата.

## 4. Учётная запись и пробный запуск

Служба подключается к SQL Server через Windows Integrated Authentication. Выбрать служебную учётную запись с правом «Вход в качестве службы». Предоставить ей чтение и выполнение в каталоге приложения, запись в `logs` и чтение закрытого ключа серверного сертификата (certlm.msc → Личное → Сертификаты → сертификат → Все задачи → Управление закрытыми ключами). В SQL Server обеспечить Windows login, доступ к целевой базе и только нужные SELECT на представления и EXECUTE на процедуры. При переносе использовать сервисную УЗ, которой выданы эти права.

На сервере проверить путь к Java и запустить из консоли:

```powershell
Set-Location C:\Services\mssqlapi
$java = (Get-Command java.exe).Source
& $java -XshowSettings:properties -version 2>&1 | Select-String 'java.home|os.arch|64-Bit'
& $java -jar .\mssqlapi.jar .\mssqlapi.xml
```

Ожидается `os.arch = amd64`. При старте в логе появятся alias, сведения о закрытом ключе и порт HTTPS. Доступ к SQL проверяется при первом запросе. Остановить консольный экземпляр через Ctrl+C перед запуском службы.

## 5. Сборка и регистрация собственной службы

В архиве каталог `windows-service` содержит C#-исходник на `ServiceBase` и настройки службы. Собирать на Windows x64 с .NET Framework 4.7.2 или 4.8 и компилятором Framework64. В PowerShell из корня репозитория:

```powershell
$csc = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if (!(Test-Path $csc)) { throw "Для сборки нужен .NET Framework с Framework64 csc.exe" }
& $csc /nologo /target:winexe /platform:x64 /optimize+ /r:System.Configuration.dll /r:System.ServiceProcess.dll /out:windows-service\MssqlApiService.exe windows-service\MssqlApiService.cs
if ($LASTEXITCODE -ne 0) { throw 'Ошибка сборки службы' }
```

Скопировать `MssqlApiService.exe` и `MssqlApiService.exe.config` рядом с `mssqlapi.jar` и `mssqlapi.xml` в каталог установки. В файле `MssqlApiService.exe.config` указать в `JavaPath` полный путь к проверенному java.exe. Значение `WorkingDirectory="."` (настройка с ключом WorkingDirectory) означает каталог EXE. Служба запускает Java с аргументами `-jar "mssqlapi.jar" "mssqlapi.xml"`, подставляя полные пути. Она ждёт до 20 секунд сообщения Java об открытии HTTPS-порта. Учётка, PID, stdout и stderr пишутся в `logs\service-host.log`.

В PowerShell от администратора зарегистрировать службу. Windows запросит учётную запись и пароль. У выбранной УЗ должно быть право «Вход в качестве службы» и права из раздела 4.

```powershell
Set-Location C:\Services\mssqlapi
$exe = (Resolve-Path .\MssqlApiService.exe).Path
$account = Get-Credential -Message 'Служебная учётная запись для mssqlapi'
New-Service -Name mssqlapi -DisplayName 'mssqlapi' -BinaryPathName ('"' + $exe + '"') -StartupType Automatic -Credential $account -ErrorAction Stop
Start-Service mssqlapi
Get-CimInstance Win32_Service -Filter "Name='mssqlapi'" | Select-Object Name,State,StartName,StartMode
Get-Content .\logs\service-host.log -Tail 30
```

## 6. Проверка после запуска

С разрешённого IP выполнить запрос с клиентским сертификатом, CN которого внесён в XML. Пример для Linux с PEM-файлами. Заменить имя сервера на имя из его сертификата.

```bash
curl --fail-with-body --noproxy '*' --cacert root_ca.crt \
  --cert client.crt --key client.key \
  https://sql-api.example.org:8443/api/identity
```

Ожидаются HTTP 200 и JSON-массив с полями `sql_login` и `database_name`. Сверить SQL login с ожидаемой учётной записью службы, затем проверить один рабочий маршрут. Консольная проверка от имени администратора использует его собственный Windows login.

| Признак | Что проверить |
|---|---|
| Служба завершается при старте | logs/service-host.log и журнал System → Service Control Manager, абсолютный путь к Java, пути из XML, доступ к сертификату и его закрытому ключу. |
| Ошибка TLS до HTTP | SAN сервера, доверие к цепочкам с обеих сторон, клиентский сертификат и CN. |
| HTTP 403 | Исходный IP клиента, который видит сервис, и список clients/ip. |
| HTTP 503 на /api/identity | Причина в логе приложения. При UnsatisfiedLinkError проверить x64 JVM, имя и версию DLL. При Login failed проверить Windows login службы и доступ к базе. |
| /api/identity работает, рабочий маршрут возвращает 503 | База и схема объекта в SQL маршрута, права SELECT или EXECUTE, подробности ошибки в логе. |

## 7. Управление и обновление

Из каталога установки, в PowerShell от администратора:

```powershell
Get-Service mssqlapi
Stop-Service mssqlapi
# При обновлении заменить JAR после остановки. Сохранить серверный mssqlapi.xml.
Start-Service mssqlapi
```

Для удаления регистрации остановить службу и выполнить `sc.exe delete mssqlapi`. После обновления снова проверить /api/identity.

[Репозиторий проекта](https://github.com/Constantine-SRV/mssqlapi) · [Microsoft JDBC 12.10.1](https://techcommunity.microsoft.com/blog/sqlserver/hotfix-jdbc-driver-12-10-1-for-sql-server-released/4427673) · [Карточка x64 DLL](https://central.sonatype.com/artifact/com.microsoft.sqlserver/mssql-jdbc_auth/12.10.1.x64)
