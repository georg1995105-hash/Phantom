(() => {
  'use strict';
  const labels = document.querySelectorAll('[data-release]');
  if (!labels.length || !window.fetch || !window.AbortController) return;
  const icons = {subscriptions:'layers',servers:'signal',traffic:'route',interface:'sliders',backup:'backup',ota:'refresh'};
  const ns = 'http://www.w3.org/2000/svg';
  const txt = (v,max) => typeof v === 'string' && v.trim().length > 0 && v.length <= max;
  const list = (v,min,max) => Array.isArray(v) && v.length >= min && v.length <= max;
  const el = (tag,text,cls) => {
    const node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text !== undefined) node.textContent = text;
    return node;
  };
  function icon(name) {
    const svg = document.createElementNS(ns,'svg');
    svg.setAttribute('class','icon'); svg.setAttribute('aria-hidden','true');
    const use = document.createElementNS(ns,'use');
    use.setAttribute('href','#i-'+name); svg.append(use); return svg;
  }
  function count(n,one,few,many) {
    const last = n%10, tens = n%100;
    return n+' '+(last===1&&tens!==11?one:last>=2&&last<=4&&(tens<12||tens>14)?few:many);
  }
  function validCatalog(c) {
    if (!c || c.schema!==1 || !list(c.features,1,12) || !list(c.protocol_groups,1,4) ||
      !list(c.devices,1,8) || !c.devices.every(x=>txt(x,60)) ||
      !txt(c.install_summary,500) || !list(c.faq,1,12)) return false;
    const ids=new Set(), cores=new Set(), names=new Set();
    for(const x of c.features) {
      if(!x || typeof x.id!=='string' || !/^[a-z][a-z0-9-]{0,39}$/.test(x.id) ||
        ids.has(x.id) || !txt(x.title,80)||!txt(x.description,400)) return false;
      ids.add(x.id);
    }
    for(const g of c.protocol_groups){
      if(!g || !txt(g.core,60)||cores.has(g.core)||!list(g.protocols,1,20)||typeof g.note!=='string'||g.note.length>300)return false;
      cores.add(g.core);
      for(const p of g.protocols){
        if(!p||!txt(p.name,60)||names.has(p.name)||(p.detail!==undefined&&!txt(p.detail,200)))return false;
        names.add(p.name);
      }
    }
    return names.size<=40 && c.faq.every(f=>f&&txt(f.question,160)&&txt(f.answer,600)&&(f.store_link===undefined||typeof f.store_link==='boolean'));
  }
  // Only paraphrase a known description. New release text always takes precedence.
  const summaries = new Map([
    ['subscriptions', {
      original: "Добавляйте несколько подписок, импортируйте ссылки и ключи из буфера или по QR-коду. Новые провайдеры получают отдельные идентификаторы устройства.",
      brief: 'Добавьте ссылку или ключ из буфера обмена либо отсканируйте QR-код подписки.'
    }],
    ['servers', {
      original: "Пинг обновляется при смене сети. Для Hysteria 2 проверяется HTTPS через туннель. В режиме трёх замеров XHTTP учитывается разброс задержки, а при автоматическом переподключении в той же сети — скорость недавних загрузок. При зависании XHTTP можно разрешить переход на «Автовыбор» той же подписки.",
      brief: 'Сравните время отклика серверов. Чем оно меньше, тем быстрее сервер отвечает.'
    }],
    ['traffic', {
      original: "Выбирайте приложения для туннелирования, настройте DNS и доступ к локальной сети.",
      brief: 'Выберите, какие приложения будут выходить в интернет через VPN.'
    }],
    ['interface', {
      original: "Android 8.0+, телефоны, планшеты и TV. Темы, управление пультом и плитка быстрого доступа Android.",
      brief: 'Смените тему на телефоне или управляйте подключением с пульта телевизора.'
    }],
    ['backup', {
      original: "Защищайте копии подписок и настроек паролем. Старые архивы можно импортировать. На Android TV приложение проверяет записанный архив и показывает, где он сохранён.",
      brief: 'Сохраните подписки и настройки в резервной копии и защитите её паролем.'
    }],
    ['ota', {
      original: "Обновление из приложения с проверкой целостности и подписи. Дельта-патчи при наличии, иначе полный APK. После установки приложение пытается восстановить активный VPN в фоне и при открытии. Phantom получает только стабильные обновления.",
      brief: 'Обновляйте Phantom прямо в приложении. Перед установкой оно проверит файл.'
    }]
  ]);
  function renderSite(site) {
    const c = site.catalog;
    const features = c.features.map((item,i)=>{
      const card=el('article',undefined,'feature-card');
      const mark=el('div',undefined,'feature-icon'); mark.append(icon(icons[item.id]||'check'));
      const num=el('span',String(i+1).padStart(2,'0'),'feature-number'); num.setAttribute('aria-hidden','true');
      const copy = summaries.get(item.id);
      const summary = copy?.original === item.description ? copy.brief : null;
      card.append(mark,num,el('h3',item.title),el('p',summary || item.description));
      if (summary) {
        const more = el('details', undefined, 'feature-detail');
        const toggle = el('summary','Подробнее');
        toggle.setAttribute('aria-label','Подробнее о функции «'+item.title+'»');
        more.append(toggle,el('p',item.description));
        card.append(more);
      }
      return card;
    });
    const groups = c.protocol_groups.map((group,i)=>{
      const card=el('article',undefined,'protocol-core'+(group.protocols.length>3?' protocol-xray':''));
      const head=el('div',undefined,'protocol-core-header');
      const title=el('h3',group.core); title.id='release-core-'+i; card.setAttribute('aria-labelledby',title.id);
      head.append(title,el('span',count(group.protocols.length,'протокол','протокола','протоколов'),'core-count'));
      const protocols=el('ul',undefined,'protocol-list');
      for(const p of group.protocols){
        const row=el('li',undefined,p.detail?'protocol-vless':undefined); row.append(el('strong',p.name));
        if(p.detail)row.append(el('span',p.detail)); protocols.append(row);
      }
      card.append(head,protocols); if(group.note)card.append(el('p',group.note,'core-note')); return card;
    });
    const faq=c.faq.map(f=>{
      const d=el('details'),p=el('p',f.answer); d.append(el('summary',f.question),p);
      if(f.store_link){
        const a=el('a','Официальный магазин');a.href='https://go.veor.pro/';
        p.append(document.createTextNode(' '),a,document.createTextNode('.'));
      }
      return d;
    });
    const highlights=c.features.slice(0,4).map(item=>{const d=el('div');d.append(icon(icons[item.id]||'check'),el('span',item.title));return d;});
    document.getElementById('release-features').replaceChildren(...features);
    document.getElementById('release-protocols').replaceChildren(...groups);
    document.getElementById('release-devices').replaceChildren(...c.devices.map(x=>el('span',x)));
    document.getElementById('release-highlights').replaceChildren(...highlights);
    document.getElementById('release-faq').replaceChildren(...faq);
    document.getElementById('release-install-summary').textContent=c.install_summary;
    const total=c.protocol_groups.reduce((n,g)=>n+g.protocols.length,0);
    const title=document.getElementById('protocols-title');
    const coreCount=c.protocol_groups.length;
    title.replaceChildren(document.createTextNode(count(total,'протокол','протокола','протоколов')+'.'),el('br'),
      el('span',coreCount===2?'Два сетевых ядра.':count(coreCount,'сетевое ядро','сетевых ядра','сетевых ядер')+'.'));
    document.getElementById('release-protocol-intro').textContent='При импорте ссылки Phantom читает настройки подключения из профиля. Вручную выбирать сетевое ядро не нужно.';
    document.getElementById('release-changes-version').textContent=site.tag_name.slice(1);
    document.getElementById('release-notes').replaceChildren(...site.notes.map(n=>el('li',n)));
    document.querySelectorAll('[data-catalog]').forEach(n=>n.hidden=false);
    document.querySelectorAll('[data-catalog-fallback]').forEach(n=>n.hidden=true);
  }
  const controller=new AbortController();
  const timeout=window.setTimeout(()=>controller.abort(),8000);
  fetch('/download/phantom-version.json',{signal:controller.signal,cache:'no-store',credentials:'omit'})
    .then(r=>r.ok?r.json():Promise.reject(new Error('Release unavailable')))
    .then(release=>{
      if(!release || release.channel!=='stable' || typeof release.tag_name!=='string' ||
        !/^v\d+\.\d+\.\d+$/.test(release.tag_name) || release.version!==release.tag_name.slice(1) ||
        !Number.isSafeInteger(release.size)||release.size<=0||release.size>=250*1024*1024||
        typeof release.sha256!=='string'||!/^[a-f0-9]{64}$/.test(release.sha256))return;
      const size=(release.size/1000000).toLocaleString('ru-RU',{maximumFractionDigits:1});
      for(const label of labels)label.textContent=`Версия ${release.version} · ${size} МБ`;
      const site=release.site;
      if(!site||site.schema!==1||site.tag_name!==release.tag_name||site.apk_sha256!==release.sha256||
        typeof site.source_sha!=='string'||!/^[a-f0-9]{40}$/.test(site.source_sha)||
        typeof release.site_sha256!=='string'||!/^[a-f0-9]{64}$/.test(release.site_sha256)||
        !validCatalog(site.catalog)||!list(site.notes,1,8)||!site.notes.every(n=>txt(n,500)))return;
      renderSite(site);
    })
    .catch(()=>{ /* Static official APK links and neutral information remain usable. */ })
    .finally(()=>window.clearTimeout(timeout));
})();
