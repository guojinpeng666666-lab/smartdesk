@echo off
setlocal
if not defined JAVA_HOME (
    if exist "C:\Program Files\Java\jdk-24\bin\java.exe" (
        set "JAVA_HOME=C:\Program Files\Java\jdk-24"
    ) else (
        echo JAVA_HOME is not set. Please set JAVA_HOME to JDK 24 directory.
        exit /b 1
    )
)
echo Using JAVA_HOME=%JAVA_HOME%
"%JAVA_HOME%\bin\java.exe" -jar "%~dp0target\server-java-0.1.0-SNAPSHOT.jar" %*
