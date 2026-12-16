import { createHash } from 'node:crypto'
import { mkdir, readFile, rename, rm, writeFile } from 'node:fs/promises'
import { resolve, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const repository = resolve(fileURLToPath(new URL('..', import.meta.url)))
const directory = join(repository, '.work', 'tools', 'postgres-17.11')
const archive = join(directory, 'postgres.zip')
const expected = '98040fae18dd9633ff95932125b0cecf0a45a1a9312e216e2a33ad03a31d4251'
const source = 'https://repo.maven.apache.org/maven2/io/zonky/test/postgres/embedded-postgres-binaries-windows-amd64/17.11.0/embedded-postgres-binaries-windows-amd64-17.11.0.jar'
const digest = bytes => createHash('sha256').update(bytes).digest('hex')

if (process.platform !== 'win32') throw new Error('Use an existing PostgreSQL server for integration tests on this platform.')
await mkdir(directory, { recursive: true })
let valid = false
try { valid = digest(await readFile(archive)) === expected } catch (missing) { if (missing.code !== 'ENOENT') throw missing }
if (!valid) {
  const response = await fetch(source, { redirect: 'error', signal: AbortSignal.timeout(60000) })
  if (!response.ok) throw new Error(`PostgreSQL download failed (${response.status}).`)
  const data = Buffer.from(await response.arrayBuffer())
  if (digest(data) !== expected) throw new Error('PostgreSQL artifact checksum does not match the pinned release.')
  const partial = archive + '.partial'
  await writeFile(partial, data, { flag: 'wx' })
  try { await rm(archive, { force: true }); await rename(partial, archive) }
  finally { await rm(partial, { force: true }) }
}
process.stdout.write(archive + '\n')
