export function startLandingMotion(root, hero, canvas) {
  const reduced = window.matchMedia('(prefers-reduced-motion: reduce)')
  const context = canvas.getContext('2d')
  const glow = root.querySelector('.landing-glow')
  const header = root.querySelector('[data-landing-scroll-header]')
  const sections = root.querySelectorAll('.landing-scene[id]')
  const sectionDots = root.querySelectorAll('[data-landing-dot]')
  const parallaxImages = root.querySelectorAll('[data-landing-parallax]')
  let playing = false
  let visible = true
  let animationFrame = 0
  let scrollFrame = 0
  let glowFrame = 0
  let activeSection = ''
  let stars = []
  let motes = []
  let shooting = []
  let width = 0
  let height = 0
  let ratio = 0
  let lastPaint = 0
  let timeUntilShot = 4200
  let glowX = window.innerWidth / 2
  let glowY = window.innerHeight / 2
  let targetX = glowX
  let targetY = glowY

  // All floating particles share the same falloff. Draw it once and reuse it.
  const moteTexture = document.createElement('canvas')
  moteTexture.width = moteTexture.height = 64
  const textureContext = moteTexture.getContext('2d')
  if (textureContext) {
    const gradient = textureContext.createRadialGradient(32, 32, 0, 32, 32, 32)
    gradient.addColorStop(0, 'rgb(150,210,255)')
    gradient.addColorStop(1, 'rgba(150,210,255,0)')
    textureContext.fillStyle = gradient
    textureContext.fillRect(0, 0, 64, 64)
  }

  function paint(elapsed) {
    const step = elapsed / (1000 / 60)
    timeUntilShot -= elapsed
    if (timeUntilShot <= 0) {
      timeUntilShot += 4200
      shooting.push({
        x: Math.random() * width * .9,
        y: Math.random() * height * .5,
        length: 120 + Math.random() * 160,
        speed: 5 + Math.random() * 6,
        life: 1,
      })
    }

    context.clearRect(0, 0, width, height)
    context.fillStyle = 'rgb(210,225,255)'
    for (const star of stars) {
      star.phase += star.speed * step
      context.globalAlpha = star.alpha * (.55 + .45 * Math.sin(star.phase))
      context.beginPath()
      context.arc(star.x, star.y, star.radius, 0, Math.PI * 2)
      context.fill()
    }

    for (const mote of motes) {
      mote.x += mote.speedX * step
      mote.y += mote.speedY * step
      if (mote.y < -10) {
        mote.y = height + 10
        mote.x = Math.random() * width
      }
      if (mote.x < -10) mote.x = width + 10
      if (mote.x > width + 10) mote.x = -10
      context.globalAlpha = mote.alpha
      context.drawImage(moteTexture, mote.x - mote.radius, mote.y - mote.radius, mote.radius * 2, mote.radius * 2)
    }
    context.globalAlpha = 1

    for (let index = shooting.length - 1; index >= 0; index--) {
      const shot = shooting[index]
      shot.x += shot.speed * 1.6 * step
      shot.y += shot.speed * .9 * step
      shot.life -= .008 * step
      if (shot.life <= 0 || shot.x > width + 200) {
        shooting.splice(index, 1)
        continue
      }
      const tailX = shot.x - shot.length
      const tailY = shot.y - shot.length * .55
      const trail = context.createLinearGradient(shot.x, shot.y, tailX, tailY)
      trail.addColorStop(0, 'rgba(255,255,255,' + shot.life + ')')
      trail.addColorStop(.4, 'rgba(120,200,255,' + shot.life * .6 + ')')
      trail.addColorStop(1, 'rgba(120,140,255,0)')
      context.strokeStyle = trail
      context.lineWidth = 1.1
      context.beginPath()
      context.moveTo(shot.x, shot.y)
      context.lineTo(tailX, tailY)
      context.stroke()
    }
  }

  function resize() {
    queueScroll()
    if (!context) return
    const { clientWidth, clientHeight } = canvas
    const nextRatio = Math.min(window.devicePixelRatio || 1, 2)
    if (!clientWidth || !clientHeight) return
    if (width === clientWidth && height === clientHeight && ratio === nextRatio) return
    width = clientWidth
    height = clientHeight
    ratio = nextRatio
    canvas.width = Math.round(width * ratio)
    canvas.height = Math.round(height * ratio)
    context.setTransform(ratio, 0, 0, ratio, 0, 0)
    const count = Math.min(190, Math.round(width * height / 12000))
    stars = Array.from({ length: count }, () => ({
      x: Math.random() * width,
      y: Math.random() * height,
      radius: .25 + Math.random() * 1.2,
      alpha: .15 + Math.random() * .55,
      phase: Math.random() * Math.PI * 2,
      speed: .004 + Math.random() * .012,
    }))
    motes = Array.from({ length: 34 }, () => ({
      x: Math.random() * width,
      y: Math.random() * height,
      radius: (.5 + Math.random() * 1.7) * 8,
      speedX: (Math.random() - .5) * .08,
      speedY: -(.05 + Math.random() * .16),
      alpha: .12 + Math.random() * .35,
    }))
    shooting = []
    paint(0)
  }

  function animate(time) {
    animationFrame = 0
    if (!playing || !visible || document.hidden) return
    if (width && height && time - lastPaint >= 32) {
      paint(lastPaint ? Math.min(time - lastPaint, 50) : 0)
      lastPaint = time
    }
    animationFrame = requestAnimationFrame(animate)
  }

  function syncAnimation() {
    if (playing && visible && !document.hidden && context) {
      if (!animationFrame) animationFrame = requestAnimationFrame(animate)
      return
    }
    cancelAnimationFrame(animationFrame)
    cancelAnimationFrame(glowFrame)
    animationFrame = 0
    glowFrame = 0
    lastPaint = 0
  }

  function updateScroll() {
    scrollFrame = 0
    const viewport = window.innerHeight
    const { top, height: pageHeight } = root.getBoundingClientRect()
    const distance = pageHeight - viewport
    const progress = distance > 0 ? Math.max(0, Math.min(1, -top / distance)) : 0
    root.style.setProperty('--landing-progress', progress)
    header?.toggleAttribute('data-landing-scrolled', top < -40)

    let sectionId = hero.id
    for (const section of sections) {
      if (section.getBoundingClientRect().top > viewport * .45) break
      sectionId = section.id
    }
    if (sectionId !== activeSection) {
      activeSection = sectionId
      for (const dot of sectionDots) {
        if (dot.dataset.landingDot === activeSection) dot.setAttribute('aria-current', 'location')
        else dot.removeAttribute('aria-current')
      }
    }

    if (!playing) return
    for (const image of parallaxImages) {
      const rect = image.parentElement.getBoundingClientRect()
      if (rect.bottom < 0 || rect.top > viewport) continue
      const speed = Number(image.dataset.landingParallax || .1)
      const offset = (viewport / 2 - rect.top - rect.height / 2) * speed
      image.style.setProperty('--landing-parallax', offset.toFixed(2) + 'px')
    }
  }

  function queueScroll() {
    if (!scrollFrame) scrollFrame = requestAnimationFrame(updateScroll)
  }

  function followPointer() {
    glowFrame = 0
    if (!playing || !visible || document.hidden) return
    glowX += (targetX - glowX) * .08
    glowY += (targetY - glowY) * .08
    const settled = Math.abs(targetX - glowX) < .5 && Math.abs(targetY - glowY) < .5
    root.style.setProperty('--landing-glow-x', (settled ? targetX : glowX).toFixed(1) + 'px')
    root.style.setProperty('--landing-glow-y', (settled ? targetY : glowY).toFixed(1) + 'px')
    if (!settled) glowFrame = requestAnimationFrame(followPointer)
  }

  function moveGlow(event) {
    if (!playing || event.pointerType !== 'mouse') return
    targetX = event.clientX
    targetY = event.clientY
    if (!glowFrame) glowFrame = requestAnimationFrame(followPointer)
  }

  const sceneVisibility = new IntersectionObserver(entries => {
    for (const entry of entries) {
      if (entry.target === root) visible = entry.isIntersecting
      else entry.target.toggleAttribute('data-landing-offscreen', !entry.isIntersecting)
    }
    syncAnimation()
  })
  const reveal = new IntersectionObserver(entries => {
    for (const entry of entries) {
      if (!entry.isIntersecting) continue
      entry.target.classList.add('landing-revealed')
      reveal.unobserve(entry.target)
    }
  }, { threshold: .18, rootMargin: '0px 0px -8% 0px' })
  const size = new ResizeObserver(resize)

  function syncMotion() {
    playing = !reduced.matches && document.documentElement.dataset.reducedMotion !== 'true'
    root.toggleAttribute('data-landing-motion', playing)
    syncAnimation()
    queueScroll()
  }

  for (const element of root.querySelectorAll('[data-landing-reveal]')) reveal.observe(element)
  for (const section of sections) sceneVisibility.observe(section)
  sceneVisibility.observe(root)
  size.observe(canvas)
  size.observe(root)
  window.addEventListener('scroll', queueScroll, { passive: true })
  window.addEventListener('resize', resize)
  document.addEventListener('visibilitychange', syncAnimation)
  if (glow) root.addEventListener('pointermove', moveGlow, { passive: true })
  reduced.addEventListener('change', syncMotion)
  const motionSetting = new MutationObserver(syncMotion)
  motionSetting.observe(document.documentElement, { attributes: true, attributeFilter: ['data-reduced-motion'] })
  syncMotion()

  return () => {
    cancelAnimationFrame(animationFrame)
    cancelAnimationFrame(scrollFrame)
    cancelAnimationFrame(glowFrame)
    sceneVisibility.disconnect()
    reveal.disconnect()
    size.disconnect()
    motionSetting.disconnect()
    window.removeEventListener('scroll', queueScroll)
    window.removeEventListener('resize', resize)
    document.removeEventListener('visibilitychange', syncAnimation)
    root.removeEventListener('pointermove', moveGlow)
    reduced.removeEventListener('change', syncMotion)
  }
}
