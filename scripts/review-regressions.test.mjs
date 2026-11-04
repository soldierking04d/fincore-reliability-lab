import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync,writeFileSync,readFileSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join,dirname} from 'node:path';
import {fileURLToPath} from 'node:url';
import {spawnSync} from 'node:child_process';
const root=fileURLToPath(new URL('../',import.meta.url));

// 用本地curl替身测试真实巡检脚本；绝不调用公网实验或创建金融数据。
function run(script,body,status='200',exit='0'){
  const dir=mkdtempSync(join(tmpdir(),'fincore-review-'));
  try{
    writeFileSync(join(dir,'curl'),`#!${process.execPath}\nconst fs=require('node:fs');const a=process.argv.slice(2);fs.writeFileSync(process.env.MOCK_ARGS,JSON.stringify(a));if(process.env.MOCK_EXIT!=='0')process.exit(Number(process.env.MOCK_EXIT));const i=a.indexOf('-o');if(i>=0){fs.writeFileSync(a[i+1],process.env.MOCK_BODY);process.stdout.write(process.env.MOCK_STATUS)}else process.stdout.write(process.env.MOCK_BODY);\n`,{mode:0o700});
    const result=spawnSync('/bin/bash',[join(root,script),'https://example.invalid'],{encoding:'utf8',timeout:5000,env:{...process.env,PATH:dir+':'+dirname(process.execPath)+':'+process.env.PATH,MOCK_ARGS:join(dir,'args.json'),MOCK_BODY:body,MOCK_STATUS:status,MOCK_EXIT:exit}});
    return {...result,args:JSON.parse(readFileSync(join(dir,'args.json'),'utf8'))};
  }finally{rmSync(dir,{recursive:true,force:true});}
}

test('只允许已审查的V8/V9/V10资金模型兼容，未知版本保持关闭',()=>{
  const helper=join(root,'scripts/deploy/schema-compatibility.sh');
  for(const value of ['8','9','10','7','11','unknown','08','8;exit 0']){
    const result=spawnSync('/bin/bash',['-c','source "$1"; fincore_schema_compatible "$2"','test',helper,value]);
    assert.equal(result.status,['8','9','10'].includes(value)?0:1,value);
  }
});

test('全链路验收解析顶层JSON状态，拒绝错误HTTP和嵌套伪PASS',()=>{
  assert.equal(run('scripts/verify-public-funds-chain.sh','{ "finalStatus" : "PASS" }').status,0);
  for(const [body,status]of [['{"child":{"finalStatus":"PASS"}}','200'],['not-json','200'],['{"finalStatus":"PASS"}','409']])assert.notEqual(run('scripts/verify-public-funds-chain.sh',body,status).status,0);
});

test('资金验收保留TLS校验，证书失败立即终止',()=>{
  const result=run('scripts/verify-public-funds-chain.sh','{}','200','60');
  assert.equal(result.status,60);
  assert(!result.args.some(a=>a==='--insecure'||a==='-k'||a==='-sk'));
});

test('告警验收接受新鲜零样本，缺数、过期和NaN均失败',()=>{
  const sample=(value,time=Date.now()/1000)=>JSON.stringify({status:'success',data:{resultType:'vector',result:[{value:[time,value]}]}});
  assert.equal(run('scripts/verify-public-alerts.sh',sample('0')).status,0);
  for(const body of [sample('0',Date.now()/1000-120),sample('NaN'),sample('1'),JSON.stringify({status:'success',data:{resultType:'vector',result:[]}})])assert.notEqual(run('scripts/verify-public-alerts.sh',body).status,0);
  const args=run('scripts/verify-public-alerts.sh',sample('0')).args.join(' ');
  assert.match(decodeURIComponent(args),/fincore_alert_rules_loaded/);
});

test('TLS巡检在信任校验失败时停止，不继续将到期时间当作通过',()=>{
  assert.equal(run('scripts/verify-public-tls.sh','', '200','60').status,60);
});

test('HTTP跳转依据实际监听端口，不相信客户端伪造的转发协议或Host',()=>{
  const conf=readFileSync(join(root,'infra/nginx/cloud.conf'),'utf8');
  const block=conf.match(/map "\$server_port\|\$host\|\$request_uri" \$fincore_redirect_https \{([\s\S]*?)\n    \}/)?.[1];
  assert(block);
  assert(!block.includes('http_x_forwarded_proto'));
  const rules=[...block.matchAll(/"~([^"]+)" (\d);/g)].map(m=>({pattern:new RegExp(m[1]),value:Number(m[2])}));
  const evaluate=value=>rules.find(r=>r.pattern.test(value))?.value??0;
  for(const value of ['80|124.223.164.254|/','80|attacker.invalid|/','80|localhost|/'])assert.equal(evaluate(value),1,value);
  for(const value of ['8081|124.223.164.254|/','80|127.0.0.1|/health','80|124.223.164.254|/.well-known/acme-challenge/token'])assert.equal(evaluate(value),0,value);
  assert(conf.includes('return 301 https://124.223.164.254$request_uri'));
  assert.match(readFileSync(join(root,'infra/caddy/Caddyfile'),'utf8'),/reverse_proxy nginx:8081/);
});

test('Nginx哈希桶可容纳最长完整查询，并禁止相对跳转泄露8081',()=>{
  const conf=readFileSync(join(root,'infra/nginx/cloud.conf'),'utf8');
  const bucket=Number(conf.match(/map_hash_bucket_size (\d+);/)?.[1]);
  const queries=[...conf.matchAll(/^\s+"(query=[^"]+)" 1;/gm)].map(m=>m[1]);
  assert(queries.length>=5);
  // Nginx 1.27.5 NGX_HASH_ELT_SIZE + 终止指针，按64位指针对齐。
  for(const query of queries){const minimum=16+Math.ceil((Buffer.byteLength(query)+2)/8)*8;assert(bucket>=minimum,`query需要${minimum}字节，当前${bucket}`);}
  assert.match(conf,/absolute_redirect off;/);
});
