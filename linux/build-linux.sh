#!/bin/bash
set -e
cd "$(dirname "$0")/.."
mkdir -p dist/MultiJ2ME-linux/classes
javac -encoding UTF-8 -source 8 -target 8 -d dist/MultiJ2ME-linux/classes linux/src/MultiJ2ME.java linux/src/TabRunner.java
cp linux/microemulator.jar dist/MultiJ2ME-linux/
cp linux/README-linux.txt dist/MultiJ2ME-linux/ 2>/dev/null || true
cat > dist/MultiJ2ME-linux/run.sh <<'EOS'
#!/bin/bash
DIR="$(cd "$(dirname "$0")" 2>/dev/null && pwd)"
[ -z "$DIR" ] && DIR="$(dirname "$0")"
# Pindah ke folder script dulu: bila folder kerja terminal sudah terhapus,
# JVM gagal inisialisasi (getcwd) bila mewarisi folder yang hilang itu.
cd "$DIR" 2>/dev/null || cd /tmp || exit 1
exec java -Xms32m -Xmx256m -XX:+UseSerialGC -Dmultij2me.emulator="$DIR/microemulator.jar" -cp "$DIR/classes" MultiJ2ME "$@"
EOS
chmod +x dist/MultiJ2ME-linux/run.sh
tar czf dist/MultiJ2ME-linux.tar.gz -C dist MultiJ2ME-linux
ls -la dist/MultiJ2ME-linux.tar.gz
