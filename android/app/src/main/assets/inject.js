(function () {
  if (window.__pkbAttach) { return; }
  window.__pkbAttach = true;

  // ---------- 修复 setBusy 漏掉文件按钮 ----------
  try {
    var _origSetBusy = window.setBusy;
    if (typeof _origSetBusy === 'function') {
      window.setBusy = function (value) {
        _origSetBusy(value);
        ['sendFile', 'saveFile', 'fileBtn'].forEach(function (id) {
          var b = document.getElementById(id);
          if (b) { b.disabled = !!value; }
        });
      };
    }
  } catch (e) {}

  // ---------- 附件队列 ----------
  var queue = [];   // {kind:'image'|'file', file:File}

  function iconFor(kind) { return (kind === 'image') ? '\uD83D\uDDBC' : '\uD83D\uDCC4'; }
  function fmtSize(n) {
    if (n < 1024) { return n + ' B'; }
    if (n < 1048576) { return (n / 1024).toFixed(1) + ' KB'; }
    return (n / 1048576).toFixed(1) + ' MB';
  }
  function status(msg, isError) {
    var st = document.getElementById('status');
    if (!st) { return; }
    st.textContent = msg;
    // 页面自带 .status.error 样式（红色），失败时启用
    if (isError) { st.classList.add('error'); } else { st.classList.remove('error'); }
  }

  function fileToBase64(file, cb) {
    var r = new FileReader();
    r.onload = function () {
      var s = String(r.result);
      cb(s.substring(s.indexOf(',') + 1));
    };
    r.onerror = function () { cb(null); };
    r.readAsDataURL(file);
  }

  // ---------- 页面内图片大图预览 ----------
  function showImagePreview(url, name) {
    var old = document.getElementById('pkbImgOv');
    if (old) { old.remove(); }
    var ov = document.createElement('div');
    ov.id = 'pkbImgOv';
    ov.style.cssText = 'position:fixed;inset:0;z-index:99998;background:rgba(0,0,0,.88);'
      + 'display:flex;flex-direction:column;align-items:center;justify-content:center;padding:16px';
    var img = document.createElement('img');
    img.src = url;
    img.style.cssText = 'max-width:100%;max-height:78vh;object-fit:contain;border-radius:8px';
    var cap = document.createElement('div');
    cap.textContent = name + '（点任意处关闭）';
    cap.style.cssText = 'color:#fff;font-size:13px;margin-top:12px;'
      + 'max-width:90%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap';
    ov.appendChild(img); ov.appendChild(cap);
    ov.addEventListener('click', function () {
      URL.revokeObjectURL(url); ov.remove();
    });
    document.body.appendChild(ov);
  }

  // ---------- chip 清单 ----------
  function chipBox() { return document.getElementById('pkbChip'); }

  function buildChip() {
    var host = document.getElementById('text');
    if (!host || !host.parentNode) { return null; }
    var box = document.createElement('div');
    box.id = 'pkbChip';
    box.style.cssText = 'display:none;align-items:flex-start;gap:8px;margin:0 0 10px;'
      + 'padding:9px 12px;border:1px solid #DCE6F5;border-radius:12px;'
      + 'background:#F5F9FF;font-size:13px;color:#15223A';
    var list = document.createElement('div');
    list.id = 'pkbChipList';
    list.style.cssText = 'flex:1;min-width:0';
    box.appendChild(list);
    var hint = document.createElement('div');
    hint.textContent = '点附件可查看';
    hint.style.cssText = 'flex:none;color:#8894a3;font-size:11px;padding-top:2px';
    box.appendChild(hint);
    host.parentNode.insertBefore(box, host.nextSibling);
    return box;
  }

  function previewItem(item) {
    if (item.kind === 'image') {
      // 图片在页面内直接看，不经过系统应用
      showImagePreview(URL.createObjectURL(item.file), item.file.name);
      return;
    }
    if (!window.PkbPreview) {
      status('预览不可用');
      return;
    }
    var mime = item.file.type || '';
    // 首选：按文件名取回当初选择时的 content:// URI，直接交给系统应用，
    // 不读内容不转码，几十上百 MB 的文件也能秒开
    if (window.PkbPreview.openPicked) {
      var picked = false;
      try {
        picked = window.PkbPreview.openPicked(item.file.name, mime);
      } catch (err) {
        picked = false;
      }
      if (picked) { return; }
    }
    // 回退：拿不到原始 URI 时把内容传过去，但必须限体积，否则大文件会 OOM
    var limit = 8 * 1024 * 1024;
    try {
      if (window.PkbPreview.maxBase64Bytes) {
        limit = Number(window.PkbPreview.maxBase64Bytes()) || limit;
      }
    } catch (err) {}
    if (item.file.size > limit) {
      status('这个文件 ' + fmtSize(item.file.size)
        + '，太大不便预览。直接点「粘贴到电脑」发送后，到电脑上看。', true);
      return;
    }
    if (!window.PkbPreview.openPreview) {
      status('预览不可用');
      return;
    }
    fileToBase64(item.file, function (b64) {
      if (b64 == null) { status('预览失败：读不了这个文件', true); return; }
      var ok = false;
      try {
        ok = window.PkbPreview.openPreview(item.file.name, mime, b64);
      } catch (err) {
        ok = false;
      }
      if (!ok) { status('预览失败：文件写入缓存出错', true); }
    });
  }

  function renderChip() {
    var box = chipBox() || buildChip();
    if (!box) { return; }
    var list = document.getElementById('pkbChipList');
    if (!list) { return; }
    list.innerHTML = '';
    if (!queue.length) { box.style.display = 'none'; return; }
    box.style.display = 'flex';
    queue.forEach(function (item, idx) {
      var row = document.createElement('div');
      row.style.cssText = 'display:flex;align-items:center;gap:6px;padding:2px 0';
      var view = document.createElement('span');
      view.style.cssText = 'flex:1;min-width:0;display:flex;align-items:center;'
        + 'gap:6px;overflow:hidden;cursor:pointer';
      var nameEl = document.createElement('span');
      nameEl.style.cssText = 'min-width:0;overflow:hidden;'
        + 'text-overflow:ellipsis;white-space:nowrap';
      nameEl.textContent = iconFor(item.kind) + ' ' + item.file.name
        + '（' + fmtSize(item.file.size) + '）';
      view.appendChild(nameEl);
      view.title = '点一下查看这个附件';
      view.addEventListener('click', function (e) {
        e.preventDefault(); e.stopPropagation();
        previewItem(item);
      });
      var del = document.createElement('button');
      del.type = 'button';
      del.setAttribute('aria-label', '移除附件');
      del.textContent = '\u00D7';
      del.style.cssText = 'border:0;background:transparent;color:#C0392B;'
        + 'font-size:20px;line-height:1;padding:0 6px;cursor:pointer;flex:none';
      del.addEventListener('click', function (e) {
        e.preventDefault(); e.stopPropagation();
        queue.splice(idx, 1);
        renderChip();
      });
      row.appendChild(view);
      row.appendChild(del);
      list.appendChild(row);
    });
  }

  function addFiles(inputEl, kind) {
    if (!inputEl || !inputEl.files) { return; }
    for (var i = 0; i < inputEl.files.length; i++) {
      queue.push({ kind: kind, file: inputEl.files[i] });
    }
    inputEl.value = '';
    renderChip();
    status('已添加 ' + queue.length + ' 个附件（图片+文件可混合）。点附件名可查看，点「粘贴到电脑」发送。');
  }

  var imgEl = document.getElementById('image');
  if (imgEl) {
    imgEl.setAttribute('multiple', 'multiple');
    imgEl.addEventListener('change', function () {
      if (!imgEl.files || !imgEl.files.length) { return; }
      addFiles(imgEl, 'image');
    });
  }
  var fileElInp = document.getElementById('file');
  if (fileElInp) {
    fileElInp.setAttribute('multiple', 'multiple');
    fileElInp.addEventListener('change', function () {
      if (!fileElInp.files || !fileElInp.files.length) { return; }
      addFiles(fileElInp, 'file');
    });
  }

  // ---------- 「粘贴到电脑」：逐个发附件，再发文字 ----------
  var pasteBtn = document.getElementById('paste');
  if (pasteBtn) {
    pasteBtn.addEventListener('click', function (e) {
      if (!queue.length) { return; }
      e.preventDefault();
      e.stopImmediatePropagation();
      var items = queue.slice();
      var t = document.getElementById('text');
      var hasText = !!(t && t.value && t.value.trim().length > 0);
      queue = [];
      renderChip();
      (async function () {
        try {
          var okCount = 0;
          var failNames = [];
          for (var i = 0; i < items.length; i++) {
            var it = items[i];
            var sent = false;
            try {
              var dt = new DataTransfer();
              dt.items.add(it.file);
              var img = document.getElementById('image');
              var fl = document.getElementById('file');
              if (it.kind === 'image' && img && typeof window.sendImage === 'function') {
                img.files = dt.files;
                await window.sendImage('paste');
                sent = true;
              } else if (it.kind === 'file' && fl && typeof window.sendFile === 'function') {
                fl.files = dt.files;
                await window.sendFile('paste');
                sent = true;
              }
              if (img) { img.value = ''; }
              if (fl) { fl.value = ''; }
            } catch (err) {
              sent = false;
            }
            if (sent) { okCount++; } else { failNames.push(it.file.name); }
          }
          var textOk = true;
          if (hasText && typeof window.sendText === 'function') {
            try {
              await window.sendText('paste');
            } catch (err) {
              textOk = false;
            }
          }
          // 结果可见：全成功只报总数，有失败必须点名，不能静默
          if (failNames.length > 0 || !textOk) {
            var parts = [];
            if (items.length > 0) {
              parts.push('成功 ' + okCount + '/' + items.length + ' 个附件');
            }
            if (failNames.length > 0) { parts.push('失败：' + failNames.join('、')); }
            if (!textOk) { parts.push('文字发送失败'); }
            status(parts.join('；') + '。可重试或检查电脑端是否在运行。', true);
          } else if (items.length > 0) {
            status('已发送 ' + okCount + ' 个附件'
              + (hasText ? ' + 文字' : '') + '。', false);
          }
        } catch (err) {
          status('发送出错：' + (err && err.message ? err.message : '未知错误'), true);
        }
      })();
    }, true);
  }

})();
