@echo off
chcp.com 65001 >nul
rem TUI launcher (Windows). 认证/地址由 TUI_API_URL 或 --base 决定。
set JAR=
for %%J in ("%~dp0..\jujin-agent-cli\target\jujin-agent-cli-*.jar") do set JAR=%%~fJ
if not defined JAR (
  echo 错误: 未找到 jujin-agent-cli\target\jujin-agent-cli-*.jar，请先 mvn package
  exit /b 1
)
set JAVA_OPTS=-Dfile.encoding=UTF-8
java %JAVA_OPTS% -jar "%JAR%" %*
