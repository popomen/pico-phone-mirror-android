// Drag & Drop + File Picker File Transfer to Android (/sdcard/Download)

import { api } from './api.js';
import { ICONS } from './icons.js';

function formatBytes(bytes) {
  if (!Number.isFinite(bytes) || bytes < 1024) return `${bytes || 0} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

export class FileDropController {
  constructor({ dropTargetEl, overlayEl, progressEl, fileInputEl, getSessionInfo, toast }) {
    this.dropTargetEl = dropTargetEl;
    this.overlayEl = overlayEl;
    this.progressEl = progressEl;
    this.fileInputEl = fileInputEl;
    this.getSessionInfo = getSessionInfo;
    this.toast = toast;
    this.dragDepth = 0;
    this.uploading = false;

    this._renderOverlay();
    this._bindEvents();
  }

  openFilePicker() {
    if (!this.fileInputEl) return;
    this.fileInputEl.value = '';
    this.fileInputEl.click();
  }

  _renderOverlay() {
    this.overlayEl.innerHTML = `
      <div class="file-drop-icon">${ICONS.upload}</div>
      <h3>松手发送到手机下载目录</h3>
      <p>文件将传输至手机 /sdcard/Download 并自动刷新媒体库</p>
    `;

    this.progressEl.innerHTML = `
      <div class="upload-progress-head">
        <span class="upload-progress-name" id="upload-file-name">正在传输…</span>
        <span class="tabular-nums" id="upload-file-pct">0%</span>
      </div>
      <div class="upload-progress-track">
        <div class="upload-progress-fill" id="upload-file-fill"></div>
      </div>
    `;
  }

  _bindEvents() {
    const hasFiles = (e) => {
      const types = e.dataTransfer?.types;
      return types && (types.includes('Files') || Array.from(types).includes('Files'));
    };

    this.dropTargetEl.addEventListener('dragenter', (e) => {
      if (!hasFiles(e)) return;
      e.preventDefault();
      this.dragDepth += 1;
      this.overlayEl.classList.add('is-visible');
    });

    this.dropTargetEl.addEventListener('dragover', (e) => {
      if (!hasFiles(e)) return;
      e.preventDefault();
      if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy';
    });

    this.dropTargetEl.addEventListener('dragleave', (e) => {
      if (!hasFiles(e)) return;
      this.dragDepth = Math.max(0, this.dragDepth - 1);
      if (this.dragDepth === 0) {
        this.overlayEl.classList.remove('is-visible');
      }
    });

    this.dropTargetEl.addEventListener('drop', (e) => {
      if (!hasFiles(e)) return;
      e.preventDefault();
      this.dragDepth = 0;
      this.overlayEl.classList.remove('is-visible');
      const files = Array.from(e.dataTransfer?.files || []);
      if (files.length > 0) {
        this.sendFiles(files);
      }
    });

    this.fileInputEl?.addEventListener('change', () => {
      const files = Array.from(this.fileInputEl.files || []);
      if (files.length > 0) {
        this.sendFiles(files);
      }
    });
  }

  async sendFiles(files) {
    if (this.uploading) {
      this.toast.info('正在传输上一个文件，请稍候…');
      return;
    }

    const session = this.getSessionInfo?.() || {};
    if (session.mode !== 'demo' && !session.serial) {
      this.toast.warn('当前未连接到真实手机，无法传输文件');
      return;
    }

    this.uploading = true;
    this.progressEl.hidden = false;

    const nameEl = this.progressEl.querySelector('#upload-file-name');
    const pctEl = this.progressEl.querySelector('#upload-file-pct');
    const fillEl = this.progressEl.querySelector('#upload-file-fill');

    const setProgress = (label, pct) => {
      nameEl.textContent = label;
      pctEl.textContent = `${pct}%`;
      fillEl.style.width = `${pct}%`;
    };

    try {
      for (let i = 0; i < files.length; i += 1) {
        const file = files[i];
        const prefix = files.length > 1 ? `(${i + 1}/${files.length}) ` : '';
        setProgress(`${prefix}${file.name}`, 0);

        if (session.mode === 'demo') {
          await this._simulateDemoTransfer((pct) => setProgress(`${prefix}${file.name}`, pct));
          this.toast.success(`演示模式：已模拟发送 ${file.name}`, {
            subtext: `${formatBytes(file.size)} · /sdcard/Download/${file.name}`,
          });
        } else {
          const res = await api.pushFile(session.serial, file, (pct) => {
            setProgress(`${prefix}${file.name}`, pct);
          });
          setProgress(`${prefix}${file.name}`, 100);
          this.toast.success(`已发送到手机下载目录`, {
            subtext: `${file.name} (${formatBytes(res.size ?? file.size)})`,
          });
        }
      }
    } catch (err) {
      this.toast.error(err.message || '文件传输失败');
    } finally {
      this.uploading = false;
      setTimeout(() => {
        if (!this.uploading) {
          this.progressEl.hidden = true;
          fillEl.style.width = '0%';
        }
      }, 650);
    }
  }

  _simulateDemoTransfer(onProgress) {
    return new Promise((resolve) => {
      let pct = 0;
      const tick = setInterval(() => {
        pct = Math.min(100, pct + 25);
        onProgress(pct);
        if (pct >= 100) {
          clearInterval(tick);
          resolve();
        }
      }, 95);
    });
  }
}
