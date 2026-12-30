import { $, request, post, submit, run, notice, el, table, num, ms } from '../js/common.js';

export async function rmi() {
  const data = await request('rmi');
  $('rmi-lines').textContent = data.logs.join('\n') || 'Chưa có lời gọi từ web.';
}

$('hello').onclick = () => run($('hello'),'hello-note','Đang gọi máy chủ bản quyền…',async () => {
  const reply = await post('rmi/hello');
  notice('hello-note',reply.message.split(' | ')[0],'good');
  await rmi();
});

submit('verify','Đang phân chia các khối cho worker…',async data => {
  $('hash-card').hidden = true;
  const result = await post('rmi/verify',data);
  notice('verify-note',result.chunks + ' khối · ' + result.workers + ' worker · ' + ms(result.elapsedMs) +
    (result.allMatched ? '\nTất cả các khối đều khớp.' : '\nCó khối không khớp.'),result.allMatched ? 'good' : 'bad');
  table('parts',result.parts.map(p => [p.index,p.host,num(p.bytes),el('code',p.sha256),p.matched ? 'Khớp' : 'Sai']));
  $('hash-card').hidden = false;
  await rmi();
});
