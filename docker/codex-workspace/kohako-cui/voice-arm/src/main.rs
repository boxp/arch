//! kohako-voice: コハコの返事を IS01 の CPU で声にする小さなプログラム。受け渡しの決まりは vault Projects/is01/kohako-cui-spec.md「IS01 向けの合成」。
//! 声の重みも文も標準入力から受け取り、音は標準出力へ返す。ファイルは開かず、文をどこにも書かない。
use std::io::{Read, Write};

const VOICE: &str = "kohako-akarui";
const FAILED: u32 = u32::MAX;
/// 1つの塊の上限。壊れた長さでメモリを使い切らないため
const MODEL_MAX: usize = 32 << 20;
const TEXT_MAX: usize = 64 << 10;
/// 日本語として読めない文の代わりに返す無音（0.05 秒）
const SILENCE: usize = chibi_say::RATE as usize / 20;

/// 長さ（4 バイト、小さい桁が先）と中身。入力の終わりなら None
fn block(from: &mut impl Read, max: usize) -> Result<Option<Vec<u8>>, ()> {
    let mut head = [0; 4];
    let mut got = 0;
    while got < 4 {
        match from.read(&mut head[got..]) {
            Ok(0) if got == 0 => return Ok(None),
            Ok(0) => return Err(()),
            Ok(n) => got += n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {}
            Err(_) => return Err(()),
        }
    }
    let length = u32::from_le_bytes(head) as usize;
    if length > max { return Err(()) }
    let mut bytes = vec![0; length];
    from.read_exact(&mut bytes).map_err(|_| ())?;
    Ok(Some(bytes))
}

/// 1 区切りの頼み: 名前の読み（1 行に「語 TAB 読み」）、NUL、文
fn request(bytes: &[u8]) -> Option<(&str, &str)> {
    std::str::from_utf8(bytes).ok()?.split_once('\0')
}

fn run() -> Result<(), &'static str> {
    let mut input = std::io::stdin().lock();
    let mut output = std::io::stdout().lock();
    let mut model = || block(&mut input, MODEL_MAX).ok().flatten().ok_or("models");
    let (tts, yomi, words) = (model()?, model()?, model()?);
    let words = String::from_utf8(words).map_err(|_| "words")?;
    let speaker = chibi_say::Speaker::from_bytes(tts, yomi, &words, VOICE, 1.0).map_err(|_| "load")?;
    let mut reply = |head: u32, body: &[u8]| {
        output.write_all(&head.to_le_bytes()).and_then(|_| output.write_all(body)).and_then(|_| output.flush()).map_err(|_| "output")
    };
    reply(0, &[])?;
    while let Some(bytes) = block(&mut input, TEXT_MAX).map_err(|_| "input")? {
        let mut pcm: Vec<u8> = Vec::new();
        let said = request(&bytes).ok_or(String::new()).and_then(|(names, text)| {
            speaker.say_with(text, names, |samples| {
                pcm.extend(samples.iter().flat_map(|v| v.to_le_bytes()));
                true
            })
        });
        if said.is_err() { reply(FAILED, &[])?; continue }
        if pcm.is_empty() { pcm.resize(SILENCE * 2, 0) }
        reply(pcm.len() as u32, &pcm)?;
    }
    Ok(())
}

fn main() {
    // メモリが足りない時は、会話ではなくこちらを先に消してもらう
    let _ = std::fs::write("/proc/self/oom_score_adj", "1000");
    // 文を含みうる詳しい理由は出さない
    if let Err(stage) = run() { eprintln!("kohako-voice: {stage}"); std::process::exit(1) }
}
