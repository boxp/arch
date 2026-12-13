// BOXP-1234。2端末分の画面を開き、合成の原本と共通の保存先だけを使う。
import assert from 'node:assert/strict'
import {existsSync} from 'node:fs'
import {extname,resolve,sep} from 'node:path'
import {createHash} from 'node:crypto'
const {chromium}=await import(process.env.PLAYWRIGHT||'playwright')
const dist=resolve(process.env.DIST)
const browser=await chromium.launch()
const rows=[]
let text='# 検算\n\nこの文を選ぶ。'
const origin='http://localhost'
const version=()=>createHash('sha256').update(text).digest('hex')
async function open(width, path='Projects/sample.md'){
 const page=await browser.newPage({viewport:{width,height:844},isMobile:width<500,hasTouch:width<500,serviceWorkers:'block'})
 page.setDefaultTimeout(12000)
 page.on('pageerror',e=>console.error(e))
 await page.route('**/*',async route=>{
 const req=route.request(),u=new URL(req.url())
 assert.equal(u.origin,origin)
 const api=u.pathname.split('/api/v1/')[1]
 if(api==='notes'){
 const source=req.postDataJSON().path
 if(source!==path)assert.equal(source,'Reviews/'+path+'.review.md')
 return route.fulfill({json:{state:'ok',note:{path:source,title:'確認',text:source===path?text:rows.map(r=>JSON.stringify(r)).join('\n'),version:version()}}})
 }
 if(api==='notes/pdf')return route.fulfill({contentType:'application/pdf',headers:{'x-note-version':version()},path:process.argv[2]})
 if(api==='board/apply'){
 const b=req.postDataJSON()
 assert.equal(b.path,path)
 const row=rows.find(r=>r.id===b.id)
 if(b.op==='review-add')rows.push({text:b.text,anchor:b.anchor,id:rows.length+1,rev:1,state:'draft'})
 else if(row.rev!==b.rev)return route.fulfill({json:{result:'conflict'}})
 else {assert(['review-edit','review-state'].includes(b.op));Object.assign(row,b,{rev:row.rev+1})}
 return route.fulfill({json:{result:'applied'}})
 }
 assert(!api?.startsWith('note-chat/'))
 if(api)return route.fulfill({json:({me:{authenticated:true},'notes/status':{enabled:true,chat:true},conversation:{enabled:true,stt:false},notifications:{items:[],unread:0}})[api]||{}})
 const file=resolve(dist,decodeURIComponent(u.pathname.slice('/kohako/'.length)))
 if(!file.startsWith(dist+sep)||!existsSync(file))return route.fulfill({status:404})
 return route.fulfill({path:file,contentType:({'.js':'text/javascript','.css':'text/css','.html':'text/html'})[extname(file)]})
 })
 await page.goto(origin+'/kohako/home.html?acting=0&face=static#note/'+encodeURIComponent(path))
 return page
}
const click=(page,name)=>page.getByRole('button',{name,exact:true}).first().click()
try{
 const pc=await open(1280)
 await click(pc,'コメント')
 await click(pc,'付ける')
 await pc.locator('.np-md p').click()
 await pc.fill('.rv-panel textarea','書きかけ')
 let warned=false
 pc.once('dialog',async d=>{warned=d.message().includes('保存していない');await d.dismiss()})
 await pc.click('#note-preview-close')
 assert(warned)
 assert.equal(await pc.inputValue('.rv-panel textarea'),'書きかけ')
 await pc.fill('.rv-panel textarea','')
 await click(pc,'やめる')
 await pc.locator('.np-md p').evaluate(el=>{const range=document.createRange();range.selectNodeContents(el);window.getSelection().removeAllRanges();window.getSelection().addRange(range)})
 await click(pc,'コメントする')
 await pc.fill('.rv-panel textarea','原稿の指摘')
 await click(pc,'下書きに保存')
 await pc.getByText('原稿の指摘',{exact:true}).waitFor()
 assert.equal(rows[0].anchor.selection,'この文を選ぶ。')
 const phone=await open(390)
 await click(phone,'コメント')
 await click(phone,'直す')
 await phone.fill('.rv-panel textarea','スマホで編集')
 await click(phone,'下書きに保存')
 await phone.getByText('スマホで編集',{exact:true}).waitFor()
 await click(pc,'解決にする')
 await pc.getByText(/先に更新/).waitFor()
 assert.equal(rows[0].state,'draft')
 text='# 新しい章\n\n改稿済み'
 await pc.reload()
 await click(pc,'コメント')
 await pc.getByText(/場所が見つかりません/).waitFor()
 await click(pc,'解決にする')
 await click(pc,'すべて')
 await click(pc,'開き直す')
 await click(pc,'取り下げる')
 await pc.getByText('取り下げ',{exact:true}).waitFor()
 for(const p of [pc,phone])assert(await p.locator('.rv-panel').evaluate(el=>el.scrollWidth<=el.clientWidth+1))
 console.log('選択・端末間編集・競合・位置不明・解決・再開・取り下げ OK')
 if(process.argv[2]){
 rows.length=0
 const pdf=await open(390,'Projects/sample.pdf')
 await pdf.waitForSelector('canvas[data-ready]')
 await click(pdf,'＋ このページにコメント')
 await pdf.locator('#note-preview-body canvas').first().click({position:{x:30,y:20}})
 await pdf.waitForSelector('.rv-point')
 await click(pdf,'ページ全体にする')
 assert.equal(await pdf.locator('.rv-point').count(),0)
 await pdf.locator('#note-preview-body canvas').first().click({position:{x:30,y:20}})
 await pdf.waitForSelector('.rv-point')
 await pdf.fill('.rv-panel textarea','印の所')
 await click(pdf,'下書きに保存')
 await pdf.getByText('印の所',{exact:true}).waitFor()
 assert(rows[0].anchor.x>0&&rows[0].anchor.y>0&&rows[0].anchor.index===1)
 await pdf.waitForSelector('.rv-pin',{state:'attached'})
 // 同じ合成PDFに対し、以前の版で保存したアンカーを返す。
 const a=rows[0].anchor
 a.sha='0'.repeat(64)
 a.hash='1'.repeat(64)
 if(a.near){
 await pdf.reload()
 await click(pdf,'コメント')
 await pdf.getByText(/印は外しています/).waitFor()
 assert.equal(await pdf.locator('.rv-pin').count(),0)
 await click(pdf,'その所へ')
 }
 a.near='以前の版だけの文字列1234'
 await pdf.reload()
 await click(pdf,'コメント')
 await pdf.getByText(/元のページは書き換わりました/).waitFor()
 assert.equal(await pdf.locator('.rv-pin').count(),0)
 await click(pdf,'今の 1 ページを見る')
 console.log('PDFの印と改版後のページ移動 OK')
 }
}finally{await browser.close()}
