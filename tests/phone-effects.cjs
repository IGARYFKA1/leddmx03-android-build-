const fs = require('node:fs');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const html = fs.readFileSync('app/src/main/assets/index.html', 'utf8');
const section = (start, end) => {
  const a = html.indexOf(start), b = html.indexOf(end, a);
  assert.ok(a >= 0 && b > a, start);
  return html.slice(a, b);
};
const elements = {};
const $ = id => elements[id] ??= {style:{}, addEventListener(){}, querySelector(){return {style:{}}}};
const opts = {source:'strip', micEq:3, mode:'wave'};
const store = new Map();
store.set('fillColor','#abcdef');
const calls = [];
const context = vm.createContext({
  $, opts, store, confirm:()=>true,activePixelCount:120,colorOrder:3,clearTimeout,effectCenterApplyTimer:null, saveOpts(){}, syncEffectCenterForMode(){},
  stripMic:false, nativeMusic:false, music:null, segmented:(_,fn)=>fn,
  document:{body:{classList:{toggle(){}}}}, themeColors:()=>[], rgbToHex:x=>x,
  window:{AndroidBle:{configureSystemMusic:(...args)=>calls.push(args)}}
});
$('micBtn').querySelector = () => ({});
$('phoneSens').value = '500';
$('phoneDiy').checked = true;
vm.runInContext([
  section('function selectStripEffect', '// Pixel count is'),
  section('function selectedControllerMusicMode', 'let effectCenterApplyTimer'),
  section('function phoneOutput()', "$('color').addEventListener"),
  section("$('micEq').onchange", '// Music presets:'),
  section('const pickSource =', 'const pickMode ='),
  "pickSource('phone');"
].join('\n'), context);
assert.equal($('originalMusicMode').value,'3');
assert.equal($('phoneDiy').checked,false);
assert.equal($('phoneOriginal').checked,true);
for (let i=1;i<=4;i++) {
  context.nativeMusic = false;
  $('micEq').value = String(i);
  $('micEq').onchange();
  assert.equal($('originalMusicMode').value,String(i));
  context.nativeMusic = true;
  $('originalMusicMode').value = String(5-i);
  $('originalMusicMode').onchange();
  assert.equal(opts.micEq,5-i);
  assert.equal($('micEq').value,String(5-i));
  for (const diy of [true,false]) {
    $('phoneDiy').checked = diy;
    $('phoneDiy').onchange();
    assert.deepEqual(calls.at(-1),[500,diy,undefined,'original','',5-i]);
    assert.equal($('originalMusicOptions').style.display,diy?'none':'grid');
  }
}
for (const [v,expected] of [[6,4],[0,1],['bad',1]]) {
  context.selectStripEffect(v);
  assert.equal(opts.micEq,expected);
}
console.log('Phone effect selection and Android bridge tests passed');

$('phoneFill').checked=true;
$('phoneFill').onchange();
assert.deepEqual(calls.at(-1),[500,false,'#abcdef','fill:120:3','',1]);
$('phoneOriginal').checked=true;
$('phoneOriginal').onchange();
assert.equal($('phoneFill').checked,false);
