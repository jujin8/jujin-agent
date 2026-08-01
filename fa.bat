@echo off
chcp.com 65001 >nul
set FA_API_URL=http://localhost:8080/api
for %%J in ("%~dp0jujin-agent-cli\target\jujin-agent-cli-*.jar") do set JAR=%%~fJ
if not defined JAR (
  echo 错误: 未找到 jujin-agent-cli\target\jujin-agent-cli-*.jar，请先 mvn package
  exit /b 1
)
java -Dfile.encoding=UTF-8 -jar "%JAR%" %*
