@echo off
echo ===================================================
echo [AlignCare] Running Prod Mode (Local H2 File DB) Test
echo ===================================================

if not exist "build\libs\scvposture.jar" (
    echo Building Spring Boot JAR first...
    call gradlew.bat bootJar
)

echo Starting AlignCare with prod profile...
java "-Dspring.profiles.active=prod" -XX:+TieredCompilation -XX:TieredStopAtLevel=1 -Xms64m -Xmx256m -jar "build\libs\scvposture.jar"
pause
