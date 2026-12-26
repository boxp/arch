#!/usr/bin/env node
// kohako-voice の代わり。仕様「IS01 向けの合成 kohako-voice」の受け渡しだけを真似る。音の代わりに、受け取った物をそのまま返す。
// 「落ちて」で終わり、「だめ」で失敗を返す。--broken は読み込みに失敗する。
let buf = Buffer.alloc(0), blocks = 0
const word = (n) => { const b = Buffer.alloc(4); b.writeUInt32LE(n); return b }
const send = (b) => { for (const byte of [b.subarray(0, 3), b.subarray(3)]) process.stdout.write(byte) }
process.stdin.on('data', (d) => {
  buf = Buffer.concat([buf, d])
  while (buf.length >= 4 && buf.length >= 4 + buf.readUInt32LE()) {
    const body = Buffer.from(buf.subarray(4, 4 + buf.readUInt32LE()))
    buf = buf.subarray(4 + body.length)
    if (++blocks === 3) process.argv.includes('--broken') ? process.exit(1) : send(word(0))
    if (blocks <= 3) continue
    const text = body.toString()
    if (text.includes('落ちて')) process.exit(1)
    if (text.includes('だめ')) send(word(0xffffffff))
    else send(Buffer.concat([word(body.length), body]))
  }
})
