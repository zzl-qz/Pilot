/* Pilot website interactive behaviors — zero external dependencies.
   Preserves site-copy-smoke.mjs contracts (EN + zh-CN) 100%. */
(function () {
  "use strict";

  var reduceMotion = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  var hasIO = "IntersectionObserver" in window;
  var isEn = (document.documentElement.lang || "").toLowerCase().indexOf("en") === 0;

  /* ── 1. Staggered Scroll Reveals ───────────────────────────────────────── */
  var reveals = Array.prototype.slice.call(document.querySelectorAll(".reveal"));
  if (!reduceMotion && hasIO && reveals.length > 0) {
    document.documentElement.classList.add("js-motion");

    var revealVisible = function (el) {
      el.classList.add("visible");
    };

    var sweepVisible = function () {
      var cutoff = window.innerHeight * 1.08;
      reveals.forEach(function (el) {
        if (el.classList.contains("visible")) return;
        if (el.getBoundingClientRect().top <= cutoff) {
          revealVisible(el);
          revealObserver.unobserve(el);
        }
      });
    };

    var revealObserver = new IntersectionObserver(function (entries) {
      entries.forEach(function (entry) {
        if (!entry.isIntersecting) return;
        var delay = Number(entry.target.dataset.delay || 0);
        if (delay > 0) {
          setTimeout(function () { revealVisible(entry.target); }, delay);
        } else {
          revealVisible(entry.target);
        }
        revealObserver.unobserve(entry.target);
      });
    }, { rootMargin: "0px 0px -4% 0px", threshold: 0.02 });

    reveals.forEach(function (el) {
      var rect = el.getBoundingClientRect();
      if (rect.top < window.innerHeight * 0.98) {
        revealVisible(el);
        return;
      }
      var parent = el.parentElement;
      if (parent && parent.children.length > 1 && parent.children.length <= 8) {
        el.dataset.delay = String((Array.prototype.indexOf.call(parent.children, el) % 4) * 55);
      }
      revealObserver.observe(el);
    });

    window.addEventListener("scroll", sweepVisible, { passive: true });
  } else {
    reveals.forEach(function (el) { el.classList.add("visible"); });
  }

  /* ── 2. Topbar Scroll State, Scroll Progress & Active Nav Spy ──────────── */
  var topbar = document.getElementById("topbar");
  var progressBar = document.getElementById("scroll-progress");

  var syncScroll = function () {
    var y = window.scrollY || window.pageYOffset || 0;
    if (topbar) topbar.classList.toggle("scrolled", y > 8);
    if (progressBar) {
      var maxScroll = document.documentElement.scrollHeight - window.innerHeight;
      var ratio = maxScroll > 0 ? Math.min(Math.max(y / maxScroll, 0), 1) : 0;
      progressBar.style.transform = "scaleX(" + ratio.toFixed(4) + ")";
    }
  };
  syncScroll();
  window.addEventListener("scroll", syncScroll, { passive: true });
  window.addEventListener("resize", syncScroll, { passive: true });

  var navLinks = Array.prototype.slice.call(document.querySelectorAll(".nav a[href^='#']"));
  if (hasIO && navLinks.length > 0) {
    var linkById = {};
    var sections = [];
    navLinks.forEach(function (link) {
      var id = link.getAttribute("href").slice(1);
      var sec = document.getElementById(id);
      if (sec) {
        linkById[id] = link;
        sections.push(sec);
      }
    });

    var navObserver = new IntersectionObserver(function (entries) {
      entries.forEach(function (entry) {
        if (!entry.isIntersecting) return;
        var id = entry.target.id;
        navLinks.forEach(function (link) {
          link.classList.toggle("active", link === linkById[id]);
        });
      });
    }, { rootMargin: "-28% 0px -58% 0px", threshold: 0 });

    sections.forEach(function (sec) { navObserver.observe(sec); });
  }

  /* ── 3. Hero Live Workbench Stage (Dark / Light / Split Compare) ───────── */
  var heroViewport = document.getElementById("hero-viewport");
  var heroModeBtns = Array.prototype.slice.call(document.querySelectorAll("[data-hero-mode]"));
  var splitRange = document.getElementById("hero-split-range");
  var heroLabel = document.getElementById("hero-stage-label");

  function setHeroMode(mode) {
    if (!heroViewport) return;
    heroViewport.classList.remove("mode-dark", "mode-light", "mode-split");
    heroViewport.classList.add("mode-" + mode);
    heroModeBtns.forEach(function (btn) {
      var active = btn.dataset.heroMode === mode;
      btn.classList.toggle("active", active);
      btn.setAttribute("aria-pressed", active ? "true" : "false");
      if (active && heroLabel && btn.dataset.stageLabel) {
        heroLabel.textContent = btn.dataset.stageLabel;
      }
    });
  }

  heroModeBtns.forEach(function (btn) {
    btn.addEventListener("click", function () {
      setHeroMode(btn.dataset.heroMode || "dark");
    });
  });

  if (splitRange && heroViewport) {
    var updateSplit = function (value) {
      var pct = Math.min(Math.max(Number(value), 8), 92);
      heroViewport.style.setProperty("--split", pct + "%");
    };
    splitRange.addEventListener("input", function () {
      updateSplit(splitRange.value);
    });
  }

  /* ── 4. Multi-View Product Cinema (#showcase) & Fullscreen Lightbox ────── */
  var cinemaTabs = Array.prototype.slice.call(document.querySelectorAll(".cinema-tab"));
  var cinemaThumbs = Array.prototype.slice.call(document.querySelectorAll(".filmstrip .thumb"));
  var cinemaImg = document.getElementById("cinema-img");
  var cinemaFrameBtn = document.getElementById("cinema-frame-btn");
  var cinemaCounter = document.getElementById("cinema-counter");
  var cinemaFilename = document.getElementById("cinema-filename");
  var cinemaBadge = document.getElementById("cinema-badge");
  var cinemaTitle = document.getElementById("cinema-title");
  var cinemaDesc = document.getElementById("cinema-desc");
  var cinemaSpecs = document.getElementById("cinema-specs");
  var cinemaPrev = document.getElementById("cinema-prev");
  var cinemaNext = document.getElementById("cinema-next");
  var cinemaZoomBtn = document.getElementById("cinema-zoom-btn");

  var slides = cinemaTabs.map(function (tab, idx) {
    var specsRaw = tab.dataset.specs || "";
    return {
      index: idx,
      src: tab.dataset.src || "",
      alt: tab.dataset.alt || "",
      badge: tab.dataset.badge || "",
      title: tab.dataset.title || tab.textContent.trim(),
      desc: tab.dataset.desc || "",
      file: tab.dataset.file || "",
      specs: specsRaw ? specsRaw.split("||") : []
    };
  });

  var currentSlide = 0;

  function renderSlide(index, animate) {
    if (!slides.length || !cinemaImg) return;
    currentSlide = (index + slides.length) % slides.length;
    var slide = slides[currentSlide];

    var applyContent = function () {
      cinemaImg.src = slide.src;
      cinemaImg.alt = slide.alt;
      if (cinemaCounter) {
        cinemaCounter.textContent =
          String(currentSlide + 1).padStart(2, "0") + " / " + String(slides.length).padStart(2, "0");
      }
      if (cinemaFilename) cinemaFilename.textContent = slide.file;
      if (cinemaBadge) cinemaBadge.textContent = slide.badge;
      if (cinemaTitle) cinemaTitle.textContent = slide.title;
      if (cinemaDesc) cinemaDesc.textContent = slide.desc;
      if (cinemaSpecs) {
        cinemaSpecs.innerHTML = "";
        slide.specs.forEach(function (item) {
          var li = document.createElement("li");
          li.textContent = item;
          cinemaSpecs.appendChild(li);
        });
      }
      if (cinemaFrameBtn) {
        cinemaFrameBtn.classList.remove("is-switching");
      }
    };

    cinemaTabs.forEach(function (tab, i) {
      var active = i === currentSlide;
      tab.classList.toggle("active", active);
      tab.setAttribute("aria-selected", active ? "true" : "false");
      tab.tabIndex = active ? 0 : -1;
    });

    cinemaThumbs.forEach(function (thumb, i) {
      var active = i === currentSlide;
      thumb.classList.toggle("active", active);
      thumb.setAttribute("aria-pressed", active ? "true" : "false");
    });

    if (animate && !reduceMotion && cinemaFrameBtn) {
      cinemaFrameBtn.classList.add("is-switching");
      setTimeout(applyContent, 90);
    } else {
      applyContent();
    }
  }

  cinemaTabs.forEach(function (tab, idx) {
    tab.addEventListener("click", function () { renderSlide(idx, true); });
    tab.addEventListener("keydown", function (event) {
      var next = null;
      if (event.key === "ArrowRight") next = (idx + 1) % slides.length;
      else if (event.key === "ArrowLeft") next = (idx - 1 + slides.length) % slides.length;
      else if (event.key === "Home") next = 0;
      else if (event.key === "End") next = slides.length - 1;
      if (next === null) return;
      event.preventDefault();
      renderSlide(next, true);
      cinemaTabs[next].focus();
    });
  });

  cinemaThumbs.forEach(function (thumb, idx) {
    thumb.addEventListener("click", function () { renderSlide(idx, true); });
  });

  if (cinemaPrev) cinemaPrev.addEventListener("click", function () { renderSlide(currentSlide - 1, true); });
  if (cinemaNext) cinemaNext.addEventListener("click", function () { renderSlide(currentSlide + 1, true); });

  /* Quick-jump pills in Hero stage */
  document.querySelectorAll("[data-jump-slide]").forEach(function (btn) {
    btn.addEventListener("click", function () {
      var idx = Number(btn.dataset.jumpSlide || 0);
      renderSlide(idx, false);
      var showcase = document.getElementById("showcase");
      if (showcase) showcase.scrollIntoView({ behavior: reduceMotion ? "auto" : "smooth" });
    });
  });

  /* Mobile Companion Mode Toggle (Both / Dark / Light) */
  var mobilePhones = document.getElementById("mobile-phones");
  var mobileBtns = Array.prototype.slice.call(document.querySelectorAll("[data-mobile-mode]"));
  mobileBtns.forEach(function (btn) {
    btn.addEventListener("click", function () {
      var mode = btn.dataset.mobileMode || "both";
      if (mobilePhones) {
        mobilePhones.classList.remove("focus-dark", "focus-light");
        if (mode === "dark") mobilePhones.classList.add("focus-dark");
        else if (mode === "light") mobilePhones.classList.add("focus-light");
      }
      mobileBtns.forEach(function (b) {
        var active = b === btn;
        b.classList.toggle("active", active);
        b.setAttribute("aria-pressed", active ? "true" : "false");
      });
    });
  });

  /* Fullscreen Retina Lightbox (7 Desktop + 2 Mobile = 9 views) */
  var lightbox = document.getElementById("lightbox");
  var lbImg = document.getElementById("lightbox-img");
  var lbTitle = document.getElementById("lightbox-title");
  var lbSub = document.getElementById("lightbox-sub");
  var lbCaption = document.getElementById("lightbox-caption");
  var lbPrev = document.getElementById("lightbox-prev");
  var lbNext = document.getElementById("lightbox-next");
  var lbClose = document.getElementById("lightbox-close");

  var mobileLightboxItems = Array.prototype.slice.call(document.querySelectorAll(".phone-btn")).map(function (btn) {
    var img = btn.querySelector("img");
    return {
      src: img ? img.getAttribute("src") : "",
      alt: img ? img.getAttribute("alt") : "",
      title: btn.dataset.title || "",
      desc: btn.dataset.desc || "",
      file: btn.dataset.file || ""
    };
  });

  var lightboxGallery = slides.concat(mobileLightboxItems);
  var lbIndex = 0;
  var lbOpener = null;

  function renderLightbox(index) {
    if (!lightboxGallery.length || !lbImg) return;
    lbIndex = (index + lightboxGallery.length) % lightboxGallery.length;
    var item = lightboxGallery[lbIndex];
    lbImg.src = item.src;
    lbImg.alt = item.alt;
    if (lbTitle) lbTitle.textContent = item.title;
    if (lbSub) {
      lbSub.textContent =
        String(lbIndex + 1).padStart(2, "0") + " / " + String(lightboxGallery.length).padStart(2, "0") +
        (item.file ? " · " + item.file : "");
    }
    if (lbCaption) lbCaption.textContent = item.desc;
  }

  function openLightbox(index, opener) {
    if (!lightbox) return;
    lbOpener = opener || document.activeElement;
    renderLightbox(index);
    lightbox.hidden = false;
    document.body.style.overflow = "hidden";
    if (lbClose) lbClose.focus();
  }

  function closeLightbox() {
    if (!lightbox || lightbox.hidden) return;
    lightbox.hidden = true;
    document.body.style.overflow = "";
    if (lbOpener && typeof lbOpener.focus === "function") lbOpener.focus();
  }

  if (cinemaFrameBtn) {
    cinemaFrameBtn.addEventListener("click", function () { openLightbox(currentSlide, cinemaFrameBtn); });
  }
  if (cinemaZoomBtn) {
    cinemaZoomBtn.addEventListener("click", function () { openLightbox(currentSlide, cinemaZoomBtn); });
  }
  document.querySelectorAll(".phone-btn").forEach(function (btn, idx) {
    btn.addEventListener("click", function () { openLightbox(slides.length + idx, btn); });
  });

  if (lbPrev) lbPrev.addEventListener("click", function () { renderLightbox(lbIndex - 1); });
  if (lbNext) lbNext.addEventListener("click", function () { renderLightbox(lbIndex + 1); });
  if (lbClose) lbClose.addEventListener("click", closeLightbox);

  if (lightbox) {
    lightbox.addEventListener("click", function (event) {
      if (event.target === lightbox || event.target.classList.contains("lightbox-body")) {
        closeLightbox();
      }
    });
  }

  document.addEventListener("keydown", function (event) {
    if (!lightbox || lightbox.hidden) return;
    if (event.key === "Escape") closeLightbox();
    else if (event.key === "ArrowLeft") renderLightbox(lbIndex - 1);
    else if (event.key === "ArrowRight") renderLightbox(lbIndex + 1);
  });

  /* ── 5. Accessible ARIA Tablists (Pipeline / Benchmarks / Security / Start) */
  function animateBarsIn(container) {
    if (!container) return;
    var bars = container.querySelectorAll(".bar-fill[data-width]");
    bars.forEach(function (bar) {
      var target = bar.dataset.width || "0%";
      if (reduceMotion) {
        bar.style.width = target;
      } else {
        bar.style.width = "0%";
        requestAnimationFrame(function () {
          requestAnimationFrame(function () {
            bar.style.width = target;
          });
        });
      }
    });
  }

  function activateTab(list, button) {
    var tabs = list.querySelectorAll('[role="tab"]');
    var activePanel = null;
    tabs.forEach(function (tab) {
      var selected = tab === button;
      tab.classList.toggle("active", selected);
      tab.setAttribute("aria-selected", selected ? "true" : "false");
      tab.tabIndex = selected ? 0 : -1;
      var panelId = tab.dataset.panel;
      if (panelId) {
        var panel = document.getElementById(panelId);
        if (panel) {
          panel.hidden = !selected;
          if (selected) activePanel = panel;
        }
      }
    });
    if (activePanel) animateBarsIn(activePanel);
  }

  document.querySelectorAll('[role="tablist"]:not([data-custom-tabs])').forEach(function (list) {
    var tabs = Array.prototype.slice.call(list.querySelectorAll('[role="tab"]'));
    tabs.forEach(function (tab, index) {
      tab.addEventListener("click", function () { activateTab(list, tab); });
      tab.addEventListener("keydown", function (event) {
        var next = null;
        if (event.key === "ArrowRight" || event.key === "ArrowDown") next = tabs[(index + 1) % tabs.length];
        else if (event.key === "ArrowLeft" || event.key === "ArrowUp") next = tabs[(index - 1 + tabs.length) % tabs.length];
        else if (event.key === "Home") next = tabs[0];
        else if (event.key === "End") next = tabs[tabs.length - 1];
        if (!next) return;
        event.preventDefault();
        activateTab(list, next);
        next.focus();
      });
    });
  });

  /* Trigger initial benchmark bar fill when #benchmarks enters viewport */
  var benchSection = document.getElementById("benchmarks");
  if (benchSection) {
    var activeBenchPanel = benchSection.querySelector(".bench-panel:not([hidden])");
    if (reduceMotion || !hasIO) {
      animateBarsIn(activeBenchPanel);
    } else {
      var benchObserver = new IntersectionObserver(function (entries) {
        entries.forEach(function (entry) {
          if (!entry.isIntersecting) return;
          var visiblePanel = benchSection.querySelector(".bench-panel:not([hidden])");
          animateBarsIn(visiblePanel);
          benchObserver.unobserve(benchSection);
        });
      }, { threshold: 0.15 });
      benchObserver.observe(benchSection);
    }
  }

  /* ── 6. Filterable 25-Doc Documentation Hub (#docs) ────────────────────── */
  var filterBtns = Array.prototype.slice.call(document.querySelectorAll(".filter-btn[data-filter]"));
  var docSearch = document.getElementById("doc-search");
  var docItems = Array.prototype.slice.call(document.querySelectorAll(".doc-item"));
  var docCount = document.getElementById("doc-count");
  var docsEmpty = document.getElementById("docs-empty");
  var docsReset = document.getElementById("docs-reset");
  var activeCategory = "all";

  function filterDocs() {
    if (!docItems.length) return;
    var query = (docSearch ? docSearch.value : "").trim().toLowerCase();
    var visible = 0;

    docItems.forEach(function (item) {
      var cat = item.dataset.cat || "";
      var catMatch = activeCategory === "all" || cat === activeCategory;
      var text = (item.textContent || "").toLowerCase();
      var queryMatch = !query || text.indexOf(query) !== -1;
      var show = catMatch && queryMatch;
      item.hidden = !show;
      if (show) visible += 1;
    });

    if (docCount) docCount.textContent = visible + " / " + docItems.length;
    if (docsEmpty) docsEmpty.hidden = visible > 0;
  }

  filterBtns.forEach(function (btn) {
    btn.addEventListener("click", function () {
      activeCategory = btn.dataset.filter || "all";
      filterBtns.forEach(function (b) {
        var active = b === btn;
        b.classList.toggle("active", active);
        b.setAttribute("aria-pressed", active ? "true" : "false");
      });
      filterDocs();
    });
  });

  if (docSearch) {
    docSearch.addEventListener("input", filterDocs);
  }
  if (docsReset) {
    docsReset.addEventListener("click", function () {
      activeCategory = "all";
      if (docSearch) docSearch.value = "";
      filterBtns.forEach(function (b) {
        var active = b.dataset.filter === "all";
        b.classList.toggle("active", active);
        b.setAttribute("aria-pressed", active ? "true" : "false");
      });
      filterDocs();
      if (docSearch) docSearch.focus();
    });
  }

  /* ── 7. Copy System (STRICT site-copy-smoke.mjs Contract) ──────────────── */
  var copiedSvg = '<svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="m5 13 4 4L19 7" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  var defaultCopyLabel = isEn ? "Copy" : "复制";
  var copyState = new WeakMap();

  function getCopyState(button) {
    var state = copyState.get(button);
    if (!state) {
      state = {
        html: button.innerHTML,
        label: button.getAttribute("aria-label") || defaultCopyLabel,
        title: button.getAttribute("title") || "",
        timer: null
      };
      copyState.set(button, state);
    }
    return state;
  }

  function clearCopyTimer(state) {
    if (state.timer !== null) {
      clearTimeout(state.timer);
      state.timer = null;
    }
  }

  function restoreButton(button, state) {
    state.timer = null;
    button.classList.remove("done", "failed");
    button.innerHTML = state.html;
    button.setAttribute("aria-label", state.label);
    if (state.title) button.title = state.title;
    else button.removeAttribute("title");
  }

  function legacyCopy(text) {
    var area = document.createElement("textarea");
    area.value = text;
    area.setAttribute("readonly", "");
    area.style.position = "fixed";
    area.style.top = "-1000px";
    document.body.appendChild(area);
    area.select();
    var ok = false;
    try { ok = document.execCommand("copy"); } catch (e) { ok = false; }
    document.body.removeChild(area);
    return ok;
  }

  function containerFor(button) {
    return button.closest(".install") || button.closest(".cmd-row") || button.parentElement;
  }

  function statusFor(button) {
    var container = containerFor(button);
    if (!container) return null;
    var parent = container.parentElement;
    var status = parent && parent.querySelector(".copy-status");
    if (!status) {
      status = document.createElement("p");
      status.className = "copy-status";
      status.setAttribute("role", "status");
      status.setAttribute("aria-live", "polite");
      container.insertAdjacentElement("afterend", status);
    }
    return status;
  }

  function clearFailure(button) {
    var container = containerFor(button);
    if (!container) return;
    button.classList.remove("failed");
    var parent = container.parentElement;
    if (!parent) return;
    var fallback = parent.querySelector(".copy-fallback");
    if (fallback) fallback.remove();
    var status = parent.querySelector(".copy-status");
    if (status) {
      status.classList.remove("is-error");
      status.textContent = "";
      status.hidden = true;
    }
  }

  function markDone(button, text) {
    var state = getCopyState(button);
    clearCopyTimer(state);
    clearFailure(button);
    button.classList.add("done");
    button.innerHTML = copiedSvg;
    button.setAttribute("aria-label", isEn ? "Copied" : "已复制");
    button.title = (isEn ? "Copied: " : "已复制：") + text.split("\n")[0];
    var status = statusFor(button);
    if (status) {
      status.classList.remove("is-error");
      status.textContent = isEn ? "Copied to clipboard." : "已复制到剪贴板。";
      status.hidden = false;
    }
    state.timer = setTimeout(function () {
      restoreButton(button, state);
    }, 1600);
  }

  function markFailed(button, text) {
    var state = getCopyState(button);
    clearCopyTimer(state);
    button.classList.remove("done");
    button.innerHTML = state.html;
    button.classList.add("failed");
    button.setAttribute("aria-label", isEn ? "Copy failed; select command manually" : "复制失败，请手动选择命令复制");
    button.title = isEn ? "Copy failed: select command manually" : "复制失败：请手动选择命令后复制";
    var status = statusFor(button);
    if (status) {
      status.hidden = false;
      status.classList.add("is-error");
      status.textContent = isEn
        ? "Copy failed: clipboard access was denied. Select the command below and press Ctrl+C (Command+C on macOS)."
        : "复制失败：浏览器拒绝了剪贴板访问。请在下方选中命令，按 Ctrl+C（macOS 为 Command+C）复制。";
    }
    var container = containerFor(button);
    var parent = container && container.parentElement;
    if (parent) {
      var existing = parent.querySelector(".copy-fallback");
      if (existing) existing.remove();
      var fallback = document.createElement("pre");
      fallback.className = "copy-fallback";
      fallback.tabIndex = 0;
      fallback.setAttribute("aria-label", isEn ? "Install command, select to copy manually" : "安装命令，可手动复制");
      fallback.textContent = text;
      status ? status.insertAdjacentElement("afterend", fallback) : parent.appendChild(fallback);
      fallback.focus();
      var range = document.createRange();
      range.selectNodeContents(fallback);
      var selection = window.getSelection();
      if (selection) {
        selection.removeAllRanges();
        selection.addRange(range);
      }
    }
    state.timer = setTimeout(function () {
      restoreButton(button, state);
    }, 4000);
  }

  function copyText(button, text) {
    function fallback() {
      if (legacyCopy(text)) markDone(button, text);
      else markFailed(button, text);
    }
    if (navigator.clipboard && window.isSecureContext) {
      navigator.clipboard.writeText(text).then(function () { markDone(button, text); }, fallback);
      return;
    }
    fallback();
  }

  document.querySelectorAll(".copy").forEach(function (button) {
    var state = getCopyState(button);
    button.dataset.label = state.label;
    button.addEventListener("click", function () {
      var text = button.dataset.copy || "";
      if (!text) return;
      copyText(button, text);
    });
  });

  /* ── 8. Tactile Pointer Spotlight on Hover-Capable Devices ─────────────── */
  if (!reduceMotion && window.matchMedia("(hover: hover)").matches) {
    document.querySelectorAll(".spot").forEach(function (card) {
      card.addEventListener("pointermove", function (event) {
        var rect = card.getBoundingClientRect();
        card.style.setProperty("--mx", (event.clientX - rect.left) + "px");
        card.style.setProperty("--my", (event.clientY - rect.top) + "px");
      });
    });
  }
})();
