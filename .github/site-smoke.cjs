const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const {chromium} = require('playwright');

const root = path.resolve(__dirname, '../direct-site');
const apk = 'https://phantom.veor.pro/download/phantom-universal-release.apk';
const catalog = {"schema":1,"features":[{"id":"subscriptions","title":"Подписки и ключи","description":"Добавляйте несколько подписок, импортируйте ссылки и ключи из буфера или по QR-коду. Обновляйте список серверов."},{"id":"servers","title":"Выбор сервера","description":"Пинг обновляется при смене сети. Для Hysteria 2 проверяется HTTPS через туннель. В режиме трёх замеров XHTTP учитывается разброс задержки, а при автоматическом переподключении в той же сети — скорость недавних загрузок. При зависании XHTTP можно разрешить переход на «Автовыбор» той же подписки."},{"id":"traffic","title":"Управление трафиком","description":"Выбирайте приложения для туннелирования, настройте DNS и доступ к локальной сети."},{"id":"interface","title":"Удобный интерфейс","description":"Android 8.0+, телефоны, планшеты и TV. Темы, управление пультом и плитка быстрого доступа Android."},{"id":"backup","title":"Резервные копии","description":"Сохраняйте и восстанавливайте подписки и настройки приложения."},{"id":"ota","title":"Обновления OTA","description":"Обновление из приложения с проверкой целостности и подписи. Дельта-патчи при наличии, иначе полный APK."}],"protocol_groups":[{"core":"Xray-core","protocols":[{"name":"VLESS","detail":"REALITY · XTLS Vision · XHTTP"},{"name":"VMess"},{"name":"Trojan"},{"name":"Shadowsocks"},{"name":"Hysteria2"}],"note":""},{"core":"sing-box","protocols":[{"name":"TUIC"},{"name":"AnyTLS"}],"note":"Для этих протоколов используется отдельное ядро sing-box."}],"devices":["Телефон","Планшет","Android TV"],"install_summary":"Одна универсальная сборка для Android 8.0 и новее: телефон, планшет и Android TV. Выбирать архитектуру процессора не нужно.","faq":[{"question":"Это приложение или VPN-подписка?","answer":"Phantom — приложение для управления подключениями. Вы можете добавить совместимую подписку своего провайдера или отдельный ключ. Доступ приобретается или предоставляется отдельно."},{"question":"Откуда загружается APK?","answer":"Кнопки на этой странице ведут на постоянную ссылку последней стабильной версии. Прямой APK автоматически синхронизируется с официальным GitHub Releases проекта Phantom."},{"question":"Нужно ли удалять прежнюю версию?","answer":"Официальные версии с той же подписью устанавливаются поверх существующей с сохранением данных. Встроенное OTA проверяет целостность APK, версию, имя пакета и подпись; при необходимости загружает полный APK."},{"question":"Есть ли версия для планшета и телевизора?","answer":"Один APK предназначен для телефона, планшета и Android TV. На телевизоре загрузите файл удобным вам способом и откройте его для установки."},{"question":"Можно продлить подписку Phantom в приложении?","answer":"Да, собственные подписки Phantom, в том числе добавленные вручную, можно продлевать в приложении.","store_link":true}]};
const fixture = {tag_name:'v9.8.7',version:'9.8.7',size:123456789,sha256:'a'.repeat(64),channel:'stable',site_sha256:'b'.repeat(64),site:{schema:1,tag_name:'v9.8.7',source_sha:'c'.repeat(40),apk_sha256:'a'.repeat(64),catalog,notes:['Тестовое изменение текущего релиза']} };
const protocols = ['VLESS','VMess','Trojan','Shadowsocks','Hysteria2','TUIC','AnyTLS'];
const mime = {'.html':'text/html; charset=utf-8','.css':'text/css','.js':'text/javascript','.webp':'image/webp','.svg':'image/svg+xml','.png':'image/png'};

const server = http.createServer((req,res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  if (u.pathname === '/download/phantom-version.json') {
    res.setHeader('Content-Type','application/json');
    res.end(JSON.stringify(fixture)); return;
  }
  const p = path.resolve(root, '.'+(u.pathname === '/' ? '/index.html' : u.pathname));
  if (!p.startsWith(root+path.sep) || !fs.existsSync(p) || !fs.statSync(p).isFile()) {
    res.writeHead(404).end(); return;
  }
  res.setHeader('Content-Type',mime[path.extname(p)]||'application/octet-stream');
  fs.createReadStream(p).pipe(res);
});

async function checkInstall(page) {
  assert.equal(await page.locator('a[href="'+apk+'"]').count(),3);
  assert.ok(await page.locator('.hero a[href="'+apk+'"]:visible').count());
  assert.ok(await page.locator('.hero a[href="https://go.veor.pro/#plans"]:visible').count());
  assert.ok(await page.locator('a[href="https://t.me/PhantomVPN_HelpDesk"]:visible').count());
  assert.ok(await page.locator('.steps > li:visible').count() >= 4);
  const qr=page.locator('img[src="./assets/download-qr.svg"]').first();
  assert.match(await qr.getAttribute('alt'),/\S/);
  assert.ok(await page.evaluate(()=>[...document.querySelectorAll('.steps h3, .step-screen img')]
    .every(el=>el.getBoundingClientRect().width >= 150)), 'Guide collapsed into the number column');
  const clipped=await page.evaluate(()=>[...document.querySelectorAll('.hero-copy, .hero h1, .hero-heading, .hero-description, .hero a, .steps > li')]
    .filter(el=>el.offsetWidth && (el.getBoundingClientRect().left < -1 ||
      el.getBoundingClientRect().right > innerWidth+1 || el.scrollWidth > el.clientWidth+1))
    .map(el=>el.outerHTML.slice(0,100)));
  assert.deepEqual(clipped,[], 'Clipped content at '+page.viewportSize().width+'px: '+clipped.join(', '));
}

async function checkPreview(page) {
  const url=await page.locator('meta[property="og:image"]').getAttribute('content');
  assert.equal(url,'https://phantom.veor.pro/assets/phantom-preview.png');
  // Decode the local candidate image, never the deployed copy.
  const size=await page.evaluate(async path=>{
    const img=new Image();
    img.src=path;
    await img.decode();
    return [img.naturalWidth,img.naturalHeight];
  },new URL(url).pathname);
  assert.deepEqual(size,[1200,630]);
}

async function checkFallback(page) {
  await checkInstall(page);
  const blocks=await page.locator('[data-catalog-fallback]:visible').allInnerTexts();
  assert.ok(blocks.length >= 3, 'Expected fallback content for features, protocols and FAQ');
  for(const block of blocks) {
    assert.ok(block.trim().length > 20);
    assert.doesNotMatch(block,/загружается|идёт загрузка|загрузка\.\.\./i);
  }
  assert.equal(await page.locator('.feature-card, .protocol-list, .faq-list details').count(),0);
  assert.equal(await page.locator('#release-changes').isVisible(),false);
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth <= innerWidth));
}

async function main() {
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const base = 'http://127.0.0.1:'+server.address().port;
  const browser = await chromium.launch(process.env.CHROME_BIN
    ? {executablePath:process.env.CHROME_BIN,headless:true}
    : {channel:'chrome',headless:true});
  try {
    for (const width of [320,340,360,361,375,393,760,761,768,820,1024,1440]) {
      const page = await browser.newPage({viewport:{width,height:900},deviceScaleFactor:1,reducedMotion:'reduce'});
      const errors=[],failures=[];
      page.on('pageerror',e=>errors.push(String(e)));
      page.on('console',m=>{if(m.type()==='error')errors.push(m.text())});
      page.on('requestfailed',r=>failures.push(r.url()+':'+r.failure()?.errorText));
      page.on('response',r=>{if(r.status()>=400)failures.push(r.status()+' '+r.url())});
      await page.goto(base+'/',{waitUntil:'networkidle'});
      await page.waitForFunction(()=>[...document.querySelectorAll('[data-release]')].every(el=>el.textContent.includes('9.8.7')));
      for (const value of await page.locator('[data-release]').allTextContents()) {
        assert.match(value,/123,5\s*МБ/);
      }
      assert.deepEqual(await page.locator('.protocol-list strong').allTextContents(),protocols);
      assert.equal(await page.locator('.feature-card').count(),6);
      assert.equal(await page.locator('.protocol-core').count(),2);
      assert.equal(await page.locator('#release-notes li').innerText(),'Тестовое изменение текущего релиза');
      await checkInstall(page);
      assert.equal(await page.locator('[data-catalog-fallback]:visible').count(),0);
      if(width===393)await checkPreview(page);
      const layout=await page.evaluate(()=>({w:innerWidth,scroll:document.documentElement.scrollWidth,body:document.body.scrollWidth,anchors:[...document.querySelectorAll('a[href^="#"]')].every(a=>document.getElementById(a.hash.slice(1))),within:[...document.querySelectorAll('.feature-card,.protocol-core,.protocol-list li')].every(e=>e.scrollWidth<=e.clientWidth+1)}));
      assert.ok(layout.scroll<=width&&layout.body<=width&&layout.anchors&&layout.within,JSON.stringify(layout));
      if(width>760) {
        for(const id of ['features','protocols','interface','install']){
          await page.locator('.nav a[href="#'+id+'"]').click();
          assert.equal(new URL(page.url()).hash,'#'+id);
        }
      }
      if(width<=760){await page.locator('.mobile-protocol-link').click();assert.equal(new URL(page.url()).hash,'#protocols');}
      await page.locator('.hero .button-link[href="#interface"]').click();
      assert.equal(new URL(page.url()).hash,'#interface');
      await page.evaluate(()=>Promise.all([...document.images].map(i=>{i.loading='eager';return i.decode().catch(()=>null)})));
      assert.equal(await page.evaluate(()=>[...document.images].every(i=>i.complete&&i.naturalWidth>0)),true);
      const faq=page.locator('.faq-list details');
      const more = page.locator('.feature-detail');
      assert.ok(await more.count() >= 1);
      for (const detail of await more.all()) {
        await detail.locator('summary').click();
        assert.ok(await detail.locator('p').isVisible());
        await detail.locator('summary').click();
      }
      assert.equal(await faq.count(),5);
      for(let i=0;i<5;i++){
        await faq.nth(i).locator('summary').click();assert.equal(await faq.nth(i).getAttribute('open'),'');
        await faq.nth(i).locator('summary').click();assert.equal(await faq.nth(i).getAttribute('open'),null);
      }
      assert.deepEqual(errors,[]);assert.deepEqual(failures,[]);
      if(width===393||width===1440){
        fs.mkdirSync('site-smoke-screens',{recursive:true});
        await page.locator('#protocols').screenshot({path:'site-smoke-screens/protocols-'+width+'.png'});
        await page.locator('#features').screenshot({path:'site-smoke-screens/features-'+width+'.png'});
        await page.evaluate(()=>scrollTo(0,0));await page.screenshot({path:'site-smoke-screens/hero-'+width+'.png'});
      }
      console.log(width+'px: layout, protocol names, dynamic version/size, links, images, FAQ PASS');
      await page.close();
    }
    // Different stable release content must replace the previous catalog, not accumulate it.
    {
      const page=await browser.newPage({viewport:{width:393,height:850}});
      const next=structuredClone(fixture);
      next.tag_name=next.site.tag_name='v9.8.8'; next.version='9.8.8';
      next.site.catalog.features=[{id:'servers',title:'Новая функция <img src=x>',description:'Проверка текста'}];
      next.site.catalog.protocol_groups=[{core:'Новое ядро',protocols:[{name:'NewProtocol'}],note:''}];
      next.site.catalog.devices=['Тестовое устройство'];
      next.site.catalog.install_summary='Новая совместимость';
      next.site.catalog.faq=[{question:'Новый вопрос?',answer:'Новый ответ'}];
      next.site.notes=['Новые изменения'];
      await page.route('**/download/phantom-version.json',r=>r.fulfill({json:next}));
      await page.goto(base+'/',{waitUntil:'networkidle'});
      await page.waitForFunction(()=>document.querySelector('.protocol-list strong')?.textContent==='NewProtocol');
      assert.deepEqual(await page.locator('.protocol-list strong').allTextContents(),['NewProtocol']);
      assert.equal(await page.locator('.feature-card h3').innerText(),'Новая функция <img src=x>');
      assert.equal(await page.locator('.feature-card img').count(),0);
      assert.equal(await page.locator('.feature-card > p').innerText(),'Проверка текста');
      assert.equal(await page.locator('#release-notes li').innerText(),'Новые изменения');
      assert.equal(await page.locator('#release-devices').innerText(),'Тестовое устройство');
      assert.equal(await page.locator('#release-install-summary').innerText(),'Новая совместимость');
      assert.equal(await page.locator('.faq-list summary').innerText(),'Новый вопрос?');
      assert.equal(await page.locator('a[href="'+apk+'"]').count(),3);
      console.log('Different stable catalog: changed features/protocols/devices/FAQ/notes, safe literal text PASS');
      await page.close();
    }
    for(const mode of ['legacy','wrong-tag','wrong-apk','invalid-catalog']){
      const page=await browser.newPage({viewport:{width:393,height:850}});
      const bad=structuredClone(fixture);
      if(mode==='legacy')delete bad.site;
      if(mode==='wrong-tag')bad.site.tag_name='v9.8.6';
      if(mode==='wrong-apk')bad.site.apk_sha256='f'.repeat(64);
      if(mode==='invalid-catalog')bad.site.catalog.protocol_groups=[];
      await page.route('**/download/phantom-version.json',r=>r.fulfill({json:bad}));
      await page.goto(base+'/',{waitUntil:'networkidle'});
      await page.waitForFunction(()=>document.querySelector('[data-release]').textContent.includes('9.8.7'));
      await checkFallback(page);
      console.log(mode+': valid APK identity, no stale claims PASS');
      await page.close();
    }
    for(const mode of ['503','bad-json','invalid-metadata','aborted','no-js']){
      const page=await browser.newPage({viewport:{width:320,height:680},javaScriptEnabled:mode!=='no-js'});
      const errors=[];
      page.on('pageerror',err=>errors.push(String(err)));
      let requested=false;
      await page.route('**/download/phantom-version.json',r=>{
        requested=true;
        if(mode==='aborted')return r.abort('connectionreset');
        if(mode==='503')return r.fulfill({status:503,body:'not ready'});
        if(mode==='bad-json')return r.fulfill({status:200,body:'broken'});
        return r.fulfill({json:{...fixture,channel:'beta'}});
      });
      await page.goto(base+'/',{waitUntil:'networkidle'});
      assert.equal(requested,mode!=='no-js');
      assert.deepEqual(await page.locator('[data-release]').allTextContents(),['Последняя стабильная версия','Официальная универсальная сборка']);
      await checkFallback(page);
      assert.deepEqual(errors,[]);
      console.log('metadata '+mode+': neutral labels, useful fallback, APK and support links PASS');
      await page.close();
    }
  }finally{
    await browser.close();server.close();
  }
}
main().catch(e=>{console.error(e);server.close();process.exit(1)});
