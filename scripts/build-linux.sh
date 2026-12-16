#!/bin/sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$root"
command -v java >/dev/null
command -v javac >/dev/null
command -v python3 >/dev/null
command -v node >/dev/null
command -v npm >/dev/null
node -e 'if (Number(process.versions.node.split(".")[0]) < 24) process.exit(1)'
mkdir -p artifacts/backend artifacts/web artifacts/admin
sh backend/mvnw --batch-mode --no-transfer-progress -f backend/pom.xml clean package
python3 scripts/java_compat.py backend/target/studio-backend-0.1.0-SNAPSHOT.jar
cp backend/target/studio-backend-0.1.0-SNAPSHOT.jar artifacts/backend/studio-backend.jar
for app in web admin; do
  npm --prefix "frontend/$app" ci --no-audit --no-fund
  npm --prefix "frontend/$app" run build -- --outDir "$root/artifacts/$app" --emptyOutDir
done

