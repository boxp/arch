// 入口。同じ 1 ファイルを、画面と、声を合成するプロセスの両方に使う。
if (process.argv[2] === '--voice-worker' && process.send) void import('./voice-worker.mjs').then((m) => m.runVoiceWorker())
else void import('./main.mjs')
