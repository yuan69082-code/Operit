async ({sources, family}) => {
  await document.fonts.ready;
  if (sources.length) {
    mermaid.initialize({
      startOnLoad: false, securityLevel: "strict", theme: "base", fontFamily: family,
      htmlLabels: false,
      themeVariables: {
        fontSize: "21px", primaryColor: "#e3f2ec", primaryBorderColor: "#427971",
        primaryTextColor: "#123e40", lineColor: "#34746d", edgeLabelBackground: "#ffffff",
        secondaryColor: "#fff2d9", tertiaryColor: "#f7eee0"
      },
      flowchart: {htmlLabels: false, useMaxWidth: false, nodeSpacing: 24, rankSpacing: 34}
    });
  }
  const proofs = [];
  for (const [index, source] of sources.entries()) {
    const figure = document.querySelector('[data-graph="' + index + '"]');
    const {svg, diagramType} = await mermaid.render("vioChart" + index, source);
    figure.innerHTML = svg;
    const root = figure.querySelector("svg");
    const nodes = root?.querySelectorAll(".node").length;
    const edges = root?.querySelectorAll(".flowchart-link").length;
    if (!nodes || !edges || !root.viewBox.baseVal.width || root.querySelector("foreignObject")) {
      throw new Error("图 " + (index+1) + " 缺少矢量节点、连接或纯 SVG 标签");
    }
    // Opaque label backgrounds keep connectors off Chinese glyphs in print and SVG.
    for (const rect of root.querySelectorAll(".edgeLabel .background")) {
      rect.style.setProperty("fill", "#fff", "important");
      rect.style.setProperty("opacity", "1", "important");
    }
    proofs.push({nodes, edges, diagramType, page:figure.closest("section").id,
                 svg:root.outerHTML});
  }
  await Promise.all(Array.from(document.images, image => image.decode()));
  await document.fonts.ready;
  const errors = [];
  const pages = Array.from(document.querySelectorAll("section"), section => {
    const main = section.querySelector("main");
    const box = main.getBoundingClientRect();
    if (!main.querySelector("h1")?.innerText.trim()) errors.push(section.id + " 标题为空");
    for (const el of main.querySelectorAll("h1,h2,h3,p,li,table,blockquote,figure,img,.pair")) {
      const rect = el.getBoundingClientRect();
      if (rect.bottom > box.bottom+1 || rect.right > box.right+1 || rect.left < box.left-1) {
        errors.push(section.id + " 越界 " + el.tagName + " " + el.textContent.slice(0,20));
      }
    }
    for (const link of main.querySelectorAll("a")) {
      const to = link.getAttribute("href");
      if (to.startsWith("#") ? !/^#p[1-9][0-9]*$/.test(to) || !document.getElementById(to.slice(1))
                             : !/^https?:[/][/]/i.test(to)) {
        errors.push(section.id + " 无效链接 " + to);
      }
    }
    if (main.scrollWidth > main.clientWidth+1) errors.push(section.id + " 内容太宽");
    for (const label of main.querySelectorAll("svg text")) {
      if (!label.textContent.trim()) continue; // Mermaid emits empty text for edges without labels.
      const rect = label.getBoundingClientRect();
      const svg = label.ownerSVGElement.getBoundingClientRect();
      if (rect.width === 0 || rect.height < 14 || rect.left < svg.left-1 || rect.right > svg.right+1 ||
          rect.bottom > svg.bottom+1 || rect.top < svg.top-1) {
        errors.push(section.id + " 图中文字过小或裁切 " + label.textContent);
      }
    }
    const origin = section.getBoundingClientRect();
    // An inline link spanning two lines is printed as two independent hotspots.
    const hotspots = Array.from(section.querySelectorAll("a[href]")).flatMap((link, anchor) => {
      const href = link.getAttribute("href");
      const target = href.startsWith("#p") ? Number(href.slice(2)) : link.href;
      const rects = [...link.getClientRects()].filter(rect => rect.width > 0 && rect.height > 0);
      if (!rects.length) errors.push(section.id + " 链接无可点击区域 " + href);
      return rects.map(rect => ({anchor, target, rect: [
        rect.left-origin.left, rect.top-origin.top, rect.right-origin.left, rect.bottom-origin.top
      ].map(px => px * 72 / 96)}));
    });
    const destinations = hotspots.map(h => h.target).filter(Number.isInteger);
    return {title: main.querySelector("h1")?.innerText, text:main.innerText, destinations, hotspots,
            labels:Array.from(main.querySelectorAll("svg text"), label => label.textContent).filter(t => t.trim())};
  });
  if (errors.length) throw new Error(errors.join("\n"));
  return {proofs, pages};
}
