// Packs folders into the one file BrowserTable.unpack reads: node pack.mjs <output> <folder> <its path inside the engine> ...
import fs from "node:fs"
import path from "node:path"
const [output, ...pairs] = process.argv.slice(2)
const size = n => { const bytes = Buffer.alloc(4); bytes.writeUInt32LE(n); return bytes }
const parts = []
for (let i = 0; i < pairs.length; i += 2) {
  const files = fs.readdirSync(pairs[i], { recursive: true, withFileTypes: true }).filter(entry => entry.isFile())
    .map(entry => path.relative(pairs[i], path.join(entry.parentPath, entry.name))).sort()
  for (const file of files) {
    const name = Buffer.from(path.posix.join(pairs[i + 1], file)), body = fs.readFileSync(path.join(pairs[i], file))
    parts.push(size(name.length), name, size(body.length), body)
  }
}
fs.writeFileSync(output, Buffer.concat(parts))
