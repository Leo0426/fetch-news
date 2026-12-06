(() => {
  const wavePeriod = 6600;
  const breezePeriod = 17800;

  const vertex = `
    attribute vec2 position;
    varying vec2 screenPoint;

    void main() {
      screenPoint = vec2(position.x, -position.y) * 0.5 + 0.5;
      gl_Position = vec4(position, 0.0, 1.0);
    }
  `;

  const fragment = `
    precision mediump float;
    uniform sampler2D cover;
    uniform vec2 cropSize;
    uniform vec2 cropOrigin;
    uniform float wavePhase;
    uniform float breezePhase;
    varying vec2 screenPoint;

    void main() {
      vec2 point = cropOrigin + screenPoint * cropSize;
      // The whole sheet lifts, with the traveling crest growing toward the right edge.
      float travel = wavePhase - 0.16 * sin(wavePhase + 0.35);
      float phase = 11.9 * point.x + 1.4 * (point.y - 0.5) - travel - 0.9;
      float widthWeight = mix(0.62, 1.0, smoothstep(0.0, 0.92, point.x));
      float lowerEdge = mix(0.86, 0.79, smoothstep(0.24, 0.79, point.x));
      float paperBand = smoothstep(0.045, 0.23, point.y)
                        * (1.0 - smoothstep(lowerEdge - 0.055, lowerEdge + 0.015, point.y));
      float strength = widthWeight * paperBand * (0.91 + 0.09 * sin(breezePhase + 0.3));
      float crest = sin(phase) + 0.19 * sin(2.0 * phase + 0.6);
      float horizontalWeight = smoothstep(0.0, 0.08, point.x) * (1.0 - smoothstep(0.91, 1.0, point.x));
      vec2 lift = paperBand * vec2(0.009 * sin(breezePhase + 0.3),
                                  0.016 * sin(breezePhase + 0.5) + 0.006 * sin(travel + 0.5));
      vec2 bend = lift + strength * vec2(0.020 * cos(phase), 0.057 * crest);
      bend.x *= horizontalWeight;
      vec3 color = texture2D(cover, point - bend).rgb;

      // Shade the folds without tinting the red backdrop or the cast shadow.
      float redness = (color.r - color.g) / max(color.r, 0.02);
      float paper = 1.0 - smoothstep(0.34, 0.66, redness);
      float fold = cos(phase + 0.5) + 0.18 * cos(2.0 * phase + 0.8);
      gl_FragColor = vec4(color * (1.0 + 0.20 * strength * paper * fold), 1.0);
    }
  `;

  function createProgram(gl) {
    const program = gl.createProgram();
    for (const [type, source] of [[gl.VERTEX_SHADER, vertex], [gl.FRAGMENT_SHADER, fragment]]) {
      const shader = gl.createShader(type);
      gl.shaderSource(shader, source);
      gl.compileShader(shader);
      gl.attachShader(program, shader);
      gl.deleteShader(shader);
    }
    gl.linkProgram(program);
    if (gl.getProgramParameter(program, gl.LINK_STATUS)) return program;
    gl.deleteProgram(program);
    return null;
  }

  function createRenderer(canvas, image) {
    const gl = canvas.getContext('webgl', { alpha: false, antialias: false, depth: false, powerPreference: 'low-power' });
    if (!gl) return null;
    const program = createProgram(gl);
    if (!program) return null;
    gl.useProgram(program);

    gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 3, -1, -1, 3]), gl.STATIC_DRAW);
    const position = gl.getAttribLocation(program, 'position');
    gl.enableVertexAttribArray(position);
    gl.vertexAttribPointer(position, 2, gl.FLOAT, false, 0, 0);

    const texture = gl.createTexture();
    gl.bindTexture(gl.TEXTURE_2D, texture);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, image);
    if (gl.getError() !== gl.NO_ERROR) return null;

    const cropSize = gl.getUniformLocation(program, 'cropSize');
    const cropOrigin = gl.getUniformLocation(program, 'cropOrigin');
    const wavePhase = gl.getUniformLocation(program, 'wavePhase');
    const breezePhase = gl.getUniformLocation(program, 'breezePhase');
    return {
      resize(width, height) {
        const scale = Math.min(window.devicePixelRatio, 1.5, Math.sqrt(900_000 / (width * height)));
        const pixelWidth = Math.max(1, Math.round(width * scale));
        const pixelHeight = Math.max(1, Math.round(height * scale));
        if (canvas.width !== pixelWidth) canvas.width = pixelWidth;
        if (canvas.height !== pixelHeight) canvas.height = pixelHeight;
        gl.viewport(0, 0, pixelWidth, pixelHeight);

        // Match the static image's object-fit and object-position during resize and motion changes.
        const fit = Math.max(width / image.naturalWidth, height / image.naturalHeight);
        const cropWidth = width / (fit * image.naturalWidth);
        const cropHeight = height / (fit * image.naturalHeight);
        const [alignX, alignY] = getComputedStyle(image).objectPosition.split(' ').map(parseFloat);
        gl.uniform2f(cropSize, cropWidth, cropHeight);
        gl.uniform2f(cropOrigin, (1 - cropWidth) * alignX / 100, (1 - cropHeight) * alignY / 100);
      },
      draw(elapsed) {
        gl.uniform1f(wavePhase, (elapsed % wavePeriod) / wavePeriod * 2 * Math.PI);
        gl.uniform1f(breezePhase, (elapsed % breezePeriod) / breezePeriod * 2 * Math.PI);
        gl.drawArrays(gl.TRIANGLES, 0, 3);
      },
    };
  }

  const art = document.querySelector('.cover-art');
  const image = art.querySelector('img');
  const canvas = art.querySelector('canvas');
  const motion = matchMedia('(prefers-reduced-motion: no-preference)');
  let renderer;
  let visible = false;
  let size;
  let frame;
  let startedAt;

  function draw(now) {
    startedAt ??= now;
    renderer.draw(now - startedAt);
    canvas.hidden = false;
    frame = requestAnimationFrame(draw);
  }

  function stop() {
    cancelAnimationFrame(frame);
    frame = undefined;
    canvas.hidden = true;
  }

  function sync() {
    if (!visible || document.hidden || !motion.matches || !size?.width || !size.height) {
      stop();
      return;
    }
    if (renderer === undefined) renderer = createRenderer(canvas, image);
    if (renderer && frame === undefined) {
      renderer.resize(size.width, size.height);
      draw(performance.now());
    }
  }

  image.decode().then(() => {
    new ResizeObserver(([entry]) => {
      size = entry.contentRect;
      if (renderer && frame !== undefined && size.width && size.height) renderer.resize(size.width, size.height);
      sync();
    }).observe(art);
    new IntersectionObserver(([entry]) => {
      visible = entry.isIntersecting;
      sync();
    }).observe(art);
    motion.addEventListener('change', sync);
    document.addEventListener('visibilitychange', sync);
    canvas.addEventListener('webglcontextlost', event => {
      event.preventDefault();
      stop();
      renderer = null;
    });
    canvas.addEventListener('webglcontextrestored', () => {
      renderer = undefined;
      sync();
    });
    size = art.getBoundingClientRect();
    visible = size.bottom > 0 && size.top < innerHeight && size.right > 0 && size.left < innerWidth;
    sync();
  }, () => {});
})();
