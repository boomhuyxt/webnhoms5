import { $, request, post, submit, run, notice, el, table, num } from '../js/common.js';

function showNodes(data) {
  $('listen').textContent = data.running ? 'Dừng nhận tin' : 'Bật nhận tin';
  $('listen').dataset.mode = data.running ? 'stop' : 'start';
  $('nodes').replaceChildren();
  for (const node of data.nodes) {
    const card = el('article','','card');
    const name = el('h3');
    const latest = node.messages[0];
    name.append(el('i','','dot' + (node.listening ? ' on' : '')),node.nodeId);
    card.append(name,el('small',(node.listening ? 'Đang nghe' : 'Đã dừng') + ' · ' +
        node.receivedCount + ' gói · ' + num(node.totalBytes) + ' byte'),
      el('p',latest?.message || node.lastError || 'Chưa có thông báo.'),
      el('small',latest?.receivedAt || ''));
    $('nodes').append(card);
  }
  table('messages',data.logs.map(m => [m.receivedAt,m.nodeId,m.message,num(m.byteLength)]),'Chưa nhận được gói tin nào.');
}

export async function multicast() {
  showNodes(await request('multicast'));
}

$('listen').onclick = () => run($('listen'),'multicast-note','Đang thay đổi trạng thái…',async () => {
  showNodes(await post('multicast/' + $('listen').dataset.mode));
  notice('multicast-note');
});

submit('multicast','Đang phát thông báo…', async data => {
  const before = await request('multicast');
  const result = await post('multicast/send', data);
  showNodes(result);
  const received = result.nodes.filter((n,i) => n.receivedCount > before.nodes[i].receivedCount &&
        n.messages[0]?.message === data.message.trim()).length;
  notice('multicast-note','Đã phát 1 gói tin. Ghi nhận ' + received + '/' + result.nodes.length +
        ' máy nhận trong lần kiểm tra này.', received === result.nodes.length ? 'good' : 'bad');
});
