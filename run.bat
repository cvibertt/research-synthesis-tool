@echo off
cd /d "%~dp0"

set "MVN=C:\Users\14383\apache-maven-3.9.14\bin\mvn.cmd"
set "JAVA_HOME=C:\Program Files\Java\jdk-21.0.10"

if not exist "%MVN%" (
  echo [ERROR] Maven not found at %MVN%
  echo Download from: https://maven.apache.org/download.cgi
  pause
  exit /b 1
)

echo Launching Research Synthesis Tool...
"%MVN%" javafx:run
pause
