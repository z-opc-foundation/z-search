(function () {
  'use strict';

  var $ = function (id) { return document.getElementById(id); };
  var apiKey = sessionStorage.getItem('zsearch_api_key') || '';

  function setStatus(msg, isError) {
    var el = $('status');
    el.textContent = msg;
    el.style.color = isError ? '#f85149' : '';
  }

  function headers(json) {
    var h = {};
    if (json) h['Content-Type'] = 'application/json';
    if (apiKey) h['Authorization'] = 'ApiKey ' + apiKey;
    return h;
  }

  async function api(method, path, body, rawBody, contentType) {
    var opts = { method: method, headers: headers(false) };
    if (rawBody !== undefined) {
      opts.body = rawBody;
      if (contentType) opts.headers['Content-Type'] = contentType;
    } else if (body !== undefined) {
      opts.headers = headers(true);
      opts.body = JSON.stringify(body);
    }
    var started = performance.now();
    var res = await fetch(path, opts);
    var text = await res.text();
    var data;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = text; }
    var ms = Math.round(performance.now() - started);
    return { ok: res.ok, status: res.status, data: data, ms: ms };
  }

  function pretty(data) {
    if (typeof data === 'string') return data;
    return JSON.stringify(data, null, 2);
  }

  function parseJson(text, label) {
    if (!text || !text.trim()) return {};
    try {
      return JSON.parse(text);
    } catch (e) {
      throw new Error(label + ' 不是合法 JSON: ' + e.message);
    }
  }

  // Tabs
  document.querySelectorAll('.tab').forEach(function (tab) {
    tab.addEventListener('click', function () {
      document.querySelectorAll('.tab').forEach(function (t) { t.classList.remove('active'); });
      document.querySelectorAll('.panel').forEach(function (p) { p.classList.remove('active'); });
      tab.classList.add('active');
      $('tab-' + tab.dataset.tab).classList.add('active');
    });
  });

  // API key
  $('apiKey').value = apiKey;
  $('saveKey').addEventListener('click', function () {
    apiKey = $('apiKey').value.trim();
    if (apiKey) sessionStorage.setItem('zsearch_api_key', apiKey);
    else sessionStorage.removeItem('zsearch_api_key');
    setStatus(apiKey ? 'API Key 已应用到当前会话' : '已清除 API Key');
  });

  // Overview
  async function loadOverview() {
    try {
      setStatus('加载概览...');
      var health = await api('GET', '/_cluster/health');
      var stats = await api('GET', '/_cluster/stats');
      var cats = await api('GET', '/_cat/indices?format=json');
      if (!health.ok || !stats.ok || !cats.ok) {
        var bad = !health.ok ? health : (!stats.ok ? stats : cats);
        throw new Error('HTTP ' + bad.status + ' ' + pretty(bad.data));
      }
      var ind = stats.data.indices || {};
      var cards = [
        { k: '集群状态', v: health.data.status, cls: 'green' },
        { k: '索引数', v: ind.count || 0, cls: '' },
        { k: '文档总数', v: (ind.docs && ind.docs.count) || 0, cls: '' },
        { k: '存储字节', v: (ind.store && ind.store.size_in_bytes) || 0, cls: '' },
        { k: '字段数', v: ind.field_count || 0, cls: '' },
        { k: '词项数', v: ind.term_count || 0, cls: '' },
        { k: '检索次数', v: stats.data.search_total || 0, cls: '' },
        { k: '写入次数', v: stats.data.index_total || 0, cls: '' }
      ];
      var cardBox = $('ovCards');
      cardBox.textContent = '';
      cards.forEach(function (c) {
        var div = document.createElement('div');
        div.className = 'card';
        var k = document.createElement('div'); k.className = 'k'; k.textContent = c.k;
        var v = document.createElement('div'); v.className = 'v ' + c.cls; v.textContent = String(c.v);
        div.appendChild(k); div.appendChild(v);
        cardBox.appendChild(div);
      });
      var tbody = $('ovTable').querySelector('tbody');
      tbody.textContent = '';
      (cats.data || []).forEach(function (r) {
        var tr = document.createElement('tr');
        ['health', 'status', 'index', 'pri', 'rep', 'docs.count', 'docs.deleted', 'store.size', 'field.count', 'term.count']
          .forEach(function (col) {
            var td = document.createElement('td');
            td.textContent = r[col] === undefined ? '' : String(r[col]);
            tr.appendChild(td);
          });
        tbody.appendChild(tr);
      });
      setStatus('概览已更新 · 耗时 ' + health.ms + ' ms');
    } catch (e) {
      setStatus(e.message, true);
    }
  }
  $('ovRefresh').addEventListener('click', loadOverview);

  // Search
  function renderHits(data) {
    var box = $('searchHits');
    box.textContent = '';
    var hits = data && data.hits && data.hits.hits ? data.hits.hits : [];
    var total = data && data.hits && data.hits.total ? data.hits.total.value : hits.length;
    $('searchMeta').textContent = 'total=' + total + ' · 返回 ' + hits.length +
      ' · took=' + (data && data.took !== undefined ? data.took : '?') + 'ms' +
      ' · max_score=' + (data && data.hits ? data.hits.max_score : '');
    hits.forEach(function (h) {
      var card = document.createElement('div');
      card.className = 'hit';
      var head = document.createElement('div');
      head.className = 'hit-head';
      var id = document.createElement('span'); id.className = 'hit-id'; id.textContent = '_id=' + h._id;
      head.appendChild(id);
      ['_index', '_score'].forEach(function (k) {
        var s = document.createElement('span');
        s.textContent = k + '=' + h[k];
        head.appendChild(s);
      });
      card.appendChild(head);
      var pre = document.createElement('pre');
      pre.textContent = pretty(h._source !== undefined ? h._source : h);
      card.appendChild(pre);
      if (h.highlight) {
        var hl = document.createElement('div');
        hl.className = 'hl';
        hl.textContent = pretty(h.highlight).replace(/<\\?\/?b>/g, '');
        card.appendChild(hl);
      }
      box.appendChild(card);
    });
  }

  $('btnSearch').addEventListener('click', async function () {
    try {
      var index = $('searchIndex').value.trim() || '*';
      var body = parseJson($('searchBody').value, '请求体');
      var q = $('searchQ').value.trim();
      if (q) {
        delete body.query;
        body.q = q;
      }
      setStatus('检索中...');
      var r = await api('POST', '/' + encodeURIComponent(index) + '/_search', body);
      $('searchRaw').textContent = pretty(r.data);
      if (!r.ok) throw new Error('HTTP ' + r.status + ' ' + pretty(r.data));
      renderHits(r.data);
      setStatus('检索完成 · 耗时 ' + r.ms + ' ms');
    } catch (e) {
      setStatus(e.message, true);
    }
  });

  // Docs
  function docTarget() {
    var id = $('docId').value.trim();
    var index = $('docIndex').value.trim();
    if (!index) throw new Error('请填写索引名');
    return { index: index, id: id };
  }
  $('btnDocPut').addEventListener('click', async function () {
    try {
      var t = docTarget();
      if (!t.id) throw new Error('PUT 需要文档 ID');
      var body = parseJson($('docBody').value, '文档');
      var r = await api('PUT', '/' + encodeURIComponent(t.index) + '/_doc/' + encodeURIComponent(t.id), body);
      $('docOut').textContent = 'HTTP ' + r.status + ' (' + r.ms + 'ms)\n' + pretty(r.data);
      setStatus(r.ok ? '写入成功' : '写入失败', !r.ok);
    } catch (e) { setStatus(e.message, true); }
  });
  $('btnDocPost').addEventListener('click', async function () {
    try {
      var t = docTarget();
      var body = parseJson($('docBody').value, '文档');
      var r = await api('POST', '/' + encodeURIComponent(t.index) + '/_doc', body);
      $('docOut').textContent = 'HTTP ' + r.status + ' (' + r.ms + 'ms)\n' + pretty(r.data);
      if (r.ok && r.data && r.data._id) $('docId').value = r.data._id;
      setStatus(r.ok ? '写入成功' : '写入失败', !r.ok);
    } catch (e) { setStatus(e.message, true); }
  });
  $('btnDocGet').addEventListener('click', async function () {
    try {
      var t = docTarget();
      if (!t.id) throw new Error('请输入文档 ID');
      var r = await api('GET', '/' + encodeURIComponent(t.index) + '/_doc/' + encodeURIComponent(t.id));
      $('docOut').textContent = 'HTTP ' + r.status + ' (' + r.ms + 'ms)\n' + pretty(r.data);
      if (r.ok && r.data && r.data._source) $('docBody').value = pretty(r.data._source);
      setStatus(r.ok ? '读取成功' : '未找到文档', !r.ok);
    } catch (e) { setStatus(e.message, true); }
  });
  $('btnDocDelete').addEventListener('click', async function () {
    try {
      var t = docTarget();
      if (!t.id) throw new Error('请输入文档 ID');
      if (!confirm('确认删除 ' + t.index + '/' + t.id + ' ?')) return;
      var r = await api('DELETE', '/' + encodeURIComponent(t.index) + '/_doc/' + encodeURIComponent(t.id));
      $('docOut').textContent = 'HTTP ' + r.status + ' (' + r.ms + 'ms)\n' + pretty(r.data);
      setStatus(r.ok ? '删除成功' : '删除失败', !r.ok);
    } catch (e) { setStatus(e.message, true); }
  });

  // Indices
  function idxName() {
    var name = $('idxName').value.trim();
    if (!name) throw new Error('请填写索引名');
    return name;
  }
  $('btnIdxCreate').addEventListener('click', async function () {
    try {
      var name = idxName();
      var body = parseJson($('idxBody').value, '创建请求体');
      var r = await api('PUT', '/' + encodeURIComponent(name), body);
      $('idxOut').textContent = 'HTTP ' + r.status + ' (' + r.ms + 'ms)\n' + pretty(r.data);
      setStatus(r.ok ? '索引已创建' : '创建失败', !r.ok);
      if (r.ok) loadOverview();
    } catch (e) { setStatus(e.message, true); }
  });
  $('btnIdxMapping').addEventListener('click', async function () {
    try {
      var name = idxName();
      var field = $('idxField').value.trim();
      var path = '/' + encodeURIComponent(name) + '/_mapping' +
        (field ? '/field/' + encodeURIComponent(field) : '');
      var r = await api('GET', path);
      $('idxOut').textContent = 'HTTP ' + r.status + ' (' + r.ms + 'ms)\n' + pretty(r.data);
      setStatus(r.ok ? '已获取 mapping' : '获取失败', !r.ok);
    } catch (e) { setStatus(e.message, true); }
  });
  $('btnIdxSettings').addEventListener('click', async function () {
    try {
      var name = idxName();
      var r = await api('GET', '/' + encodeURIComponent(name) + '/_settings');
      $('idxOut').textContent = 'HTTP ' + r.status + ' (' + r.ms + 'ms)\n' + pretty(r.data);
      setStatus(r.ok ? '已获取 settings' : '获取失败', !r.ok);
    } catch (e) { setStatus(e.message, true); }
  });
  $('btnIdxDelete').addEventListener('click', async function () {
    try {
      var name = idxName();
      if (!confirm('确认删除索引 ' + name + ' 及其全部文档？')) return;
      var r = await api('DELETE', '/' + encodeURIComponent(name));
      $('idxOut').textContent = 'HTTP ' + r.status + ' (' + r.ms + 'ms)\n' + pretty(r.data);
      setStatus(r.ok ? '索引已删除' : '删除失败', !r.ok);
      if (r.ok) loadOverview();
    } catch (e) { setStatus(e.message, true); }
  });

  loadOverview();
})();
