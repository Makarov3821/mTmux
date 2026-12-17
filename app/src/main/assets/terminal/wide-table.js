window.renderWideTable = (lines, columns, fontSize, theme, errorMessage, label) => {
  const viewport = document.getElementById("viewport");
  const grid = document.getElementById("grid");
  viewport.setAttribute("aria-label", label);
  document.body.style.background = theme.background;
  document.body.style.color = theme.foreground;
  const terminal = new Terminal({
    cols: columns + 1,
    rows: lines.length,
    fontSize,
    scrollback: 0,
    cursorBlink: false,
    disableStdin: true,
    convertEol: true,
    theme
  });
  grid.style.visibility = "hidden";
  terminal.open(grid);
  terminal.write(lines.join("\n"), () => {
    const buffer = terminal.buffer.active;
    const boundaries = [0];
    for (let i = 0; i < lines[0].length; i++) if (lines[0][i] === "┬") boundaries.push(i);
    boundaries.push(columns - 1);
    const valid = lines.every((text, row) => {
      const line = buffer.getLine(row);
      return line && line.translateToString(true) === text && (!text.startsWith("│") || boundaries.every((column) => {
        var _a;
        return ((_a = line.getCell(column)) == null ? void 0 : _a.getChars()) === "│";
      }));
    });
    if (!valid) {
      const error = document.getElementById("error");
      error.textContent = errorMessage;
      error.hidden = false;
      terminal.dispose();
      viewport.hidden = true;
      return;
    }
    grid.style.visibility = "";
    viewport.dataset.ready = "true";
  });
};
