@echo off
cd /d "%~dp0"
java -jar "%~dp0mssqlapi.jar" "%~dp0mssqlapi.xml"
exit /b %errorlevel%
