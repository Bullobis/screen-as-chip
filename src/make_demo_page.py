"""make_demo_page.py — 生成手机可扫的全屏演示页 demo/screen_link.html。

页面内嵌若干数据帧（base64 位流），用 canvas 画成 1920×1080 的像素格画面，
每帧停留 0.45 s 循环播放。手机对着屏幕录像，再用 phone_receiver.py 解码。
"""
import base64
import json
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(__file__))
import camcodec as cc
import manifest as mf

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEMO = os.path.join(BASE, "demo")
os.makedirs(DEMO, exist_ok=True)

TPL = r"""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>屏幕当芯片 · 手机拍屏传文件（全屏播放，点一下进入全屏）</title>
<style>
  html,body{margin:0;height:100%;background:#000;overflow:hidden;}
  body{display:flex;align-items:center;justify-content:center;}
  #c{image-rendering:pixelated;display:block;}
</style>
</head>
<body>
<canvas id="c" width="1920" height="1080"></canvas>
<script>
const W=1920,H=1080,CELL=4,COLS=448,ROWS=238;
const BORDER_M=24,BORDER_W=16,INNER=64;
const HOLD_MS=450;
const FRAMES=__FRAMES__;
const c=document.getElementById('c');
const ctx=c.getContext('2d');
let img=ctx.createImageData(W,H);
let u32=new Uint32Array(img.data.buffer);

function drawFrame(b64){
  const bin=atob(b64); const n=bin.length; const bytes=new Uint8Array(n);
  for(let i=0;i<n;i++) bytes[i]=bin.charCodeAt(i);
  u32.fill(0xff000000);                       // 黑底（little-endian ABGR）
  let bit=0;
  for(let r=0;r<ROWS;r++){
    const y0=INNER+r*CELL;
    for(let cc=0;cc<COLS;cc++){
      const b=(bytes[bit>>3]>>(7-(bit&7)))&1; bit++;
      if(b){
        const x0=INNER+cc*CELL;
        for(let y=y0;y<y0+CELL;y++){
          const row=y*W;
          for(let x=x0;x<x0+CELL;x++) u32[row+x]=0xffffffff;
        }
      }
    }
  }
  // 白色定位框
  for(let y=BORDER_M;y<BORDER_M+BORDER_W;y++)
    for(let x=BORDER_M;x<W-BORDER_M;x++) u32[y*W+x]=0xffffffff;
  for(let y=H-BORDER_M-BORDER_W;y<H-BORDER_M;y++)
    for(let x=BORDER_M;x<W-BORDER_M;x++) u32[y*W+x]=0xffffffff;
  for(let y=BORDER_M;y<H-BORDER_M;y++){
    for(let x=BORDER_M;x<BORDER_M+BORDER_W;x++) u32[y*W+x]=0xffffffff;
    for(let x=W-BORDER_M-BORDER_W;x<W-BORDER_M;x++) u32[y*W+x]=0xffffffff;
  }
  ctx.putImageData(img,0,0);
}
let fi=0;
function next(){ drawFrame(FRAMES[fi%FRAMES.length]); fi++; setTimeout(next,HOLD_MS); }
function fit(){
  const s=Math.min(innerWidth/W, innerHeight/H);
  c.style.width=(W*s)+'px'; c.style.height=(H*s)+'px';
}
addEventListener('resize',fit); fit();
document.body.addEventListener('click',()=>{ if(!document.fullscreenElement) document.documentElement.requestFullscreen(); });
next();
</script>
</body>
</html>
"""


def main():
    png = os.path.join(BASE, "results", "fig_pixels.png")
    if os.path.exists(png):
        data = open(png, "rb").read()
        name = "fig_pixels.png"
    else:
        data = ("把屏幕当芯片：手机拍屏传文件演示。\n"
                "这条消息从 1080p 屏幕的像素格子里被逐帧读回。—— 2026-12-18\n").encode("utf-8")
        name = "message.txt"
    payload = mf.pack(name, data)
    frames, meta = mf.encode_frames(payload, cell=4, bpp=1, nsym=32, k=223)
    encoded = []
    for i, coded in enumerate(frames):
        stream = cc.frame_stream(coded, i, len(frames), cell=4, bpp=1)
        encoded.append(base64.b64encode(np.packbits(stream).tobytes()).decode())
    html = TPL.replace("__FRAMES__", json.dumps(encoded))
    out = os.path.join(DEMO, "screen_link.html")
    with open(out, "w", encoding="utf-8") as f:
        f.write(html)
    info = dict(name=name, bytes=len(data), payload_bytes=len(payload),
                n_frames=len(frames), k_data=meta["k_data"], html_bytes=len(html))
    with open(os.path.join(DEMO, "demo_meta.json"), "w") as f:
        json.dump(info, f, ensure_ascii=False, indent=2)
    print("demo page:", out, info)


if __name__ == "__main__":
    main()