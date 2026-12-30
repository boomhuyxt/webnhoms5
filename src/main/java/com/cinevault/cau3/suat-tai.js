import { $, post, submit, notice, el, table, metrics, ms } from '../js/common.js';

submit('slots','Đang khởi động các luồng…', async data => {
  const result = await post('slots/compare',data);
  const models = [result.threadUnsynchronized, result.threadSynchronized,
    result.completableFutureUnsynchronized, result.completableFutureSynchronized];
  const cards = $('slot-results');
  cards.hidden = false;
  cards.replaceChildren();
  const events = [];
  models.slice(0,2).forEach((model, i) => {
    const card = el('article','','card');
    const color = model.raceConditionDetected ? 'bad-text' : 'good-text';
    const info = el('div','','metrics');
    metrics(info,[['Đã cấp',model.grantedCount],['Từ chối',model.rejectedCount],
      ['Còn lại',model.finalRemainingSlots,color],['Cấp vượt',model.oversoldCount,color]]);
    card.append(el('h2',i ? 'Có synchronized' : 'Không synchronized'),info);
    cards.append(card);
    for (const event of model.events) {
      events.push([event.workerName,i ? 'Có' : 'Không',event.observedBefore,event.valueAfter,event.granted ? 'Đã cấp' : 'Hết suất']);
    }
  });
  table('slot-events',events);
  $('slot-table').hidden = false;
  table('comparisons',models.map((m,i) => [
    i < 2 ? 'Thread' : 'CompletableFuture', i % 2 === 0 ? 'Tắt' : 'Bật',m.distinctWorkerThreads,
    m.grantedCount,m.rejectedCount,el('b',m.finalRemainingSlots,m.raceConditionDetected ? 'bad-text' : 'good-text'),
    ms(m.durationMs)
  ]));
  notice('slots-note',result.threadUnsynchronized.raceConditionDetected ?
    'Phát hiện tranh chấp khi không khóa bộ đếm. Hai lượt đồng bộ cấp ' + result.threadSynchronized.grantedCount + ' suất mỗi lượt.' :
    'Lượt này chưa thấy tranh chấp ở Thread. Có thể tăng độ trễ rồi thử lại.');
});
