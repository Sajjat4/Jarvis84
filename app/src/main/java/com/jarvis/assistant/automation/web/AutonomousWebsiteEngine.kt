package com.jarvis.assistant.automation.web

import android.content.Context
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Autonomous Website Creation Engine.
 * Generates complete, fully responsive, modern HTML5/CSS3/JavaScript websites
 * for any business, portfolio, agency, product, or idea.
 */
class AutonomousWebsiteEngine(private val context: Context) {

    companion object {
        private const val TAG = "WebsiteEngine"
    }

    data class WebsiteProject(
        val title: String,
        val category: String,
        val htmlContent: String,
        val localFilePath: String? = null,
        val previewUrl: String
    )

    suspend fun generateWebsite(
        topic: String,
        category: String = "business"
    ): WebsiteProject = withContext(Dispatchers.IO) {
        val cleanTopic = topic.trim().ifBlank { "Smart AI Solutions" }
        Log.i(TAG, "Generating autonomous website for: $cleanTopic ($category)")

        val generatedHtml = buildModernHtml(cleanTopic, category)

        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.cacheDir, "websites").apply { mkdirs() }
        val siteFolder = File(baseDir, "site_${System.currentTimeMillis()}").apply { mkdirs() }
        val indexFile = File(siteFolder, "index.html")

        try {
            FileOutputStream(indexFile).use { out ->
                out.write(generatedHtml.toByteArray(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error writing website file: ${e.message}", e)
        }

        WebsiteProject(
            title = cleanTopic,
            category = category,
            htmlContent = generatedHtml,
            localFilePath = indexFile.absolutePath,
            previewUrl = "file://${indexFile.absolutePath}"
        )
    }

    private fun buildModernHtml(title: String, category: String): String {
        val themeColor = when (category.lowercase()) {
            "portfolio" -> "#6366F1"
            "video", "agency" -> "#EC4899"
            "ecommerce" -> "#10B981"
            "saas" -> "#3B82F6"
            else -> "#8B5CF6"
        }

        return """
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>$title — Official Website</title>
    <meta name="description" content="Discover premium solutions, cutting-edge services, and innovative experiences at $title. Built autonomously with JARVIS.">
    <!-- Open Graph & Social Meta -->
    <meta property="og:title" content="$title — Official Website">
    <meta property="og:description" content="High performance solutions and innovative experiences.">
    <meta property="og:type" content="website">
    <link href="https://fonts.googleapis.com/css2?family=Plus+Jakarta+Sans:wght@300;400;600;700;800&display=swap" rel="stylesheet">
    <style>
        :root {
            --primary: $themeColor;
            --primary-glow: ${themeColor}40;
            --bg: #090D16;
            --surface: #111827;
            --surface-hover: #1F2937;
            --text-main: #F9FAFB;
            --text-muted: #9CA3AF;
            --border: #374151;
            --accent: #F59E0B;
        }
        * {
            margin: 0;
            padding: 0;
            box-sizing: border-box;
            font-family: 'Plus Jakarta Sans', -apple-system, sans-serif;
        }
        body {
            background-color: var(--bg);
            color: var(--text-main);
            overflow-x: hidden;
            line-height: 1.6;
        }
        /* Navbar */
        nav {
            display: flex;
            align-items: center;
            justify-content: space-between;
            padding: 1.25rem 2rem;
            background: rgba(17, 24, 39, 0.85);
            backdrop-filter: blur(16px);
            position: sticky;
            top: 0;
            z-index: 100;
            border-bottom: 1px solid rgba(255, 255, 255, 0.08);
        }
        .nav-logo {
            font-size: 1.4rem;
            font-weight: 800;
            background: linear-gradient(135deg, var(--text-main), var(--primary));
            -webkit-background-clip: text;
            -webkit-text-fill-color: transparent;
            display: flex;
            align-items: center;
            gap: 0.5rem;
        }
        .nav-links {
            display: flex;
            gap: 1.5rem;
            list-style: none;
        }
        .nav-links a {
            color: var(--text-muted);
            text-decoration: none;
            font-size: 0.95rem;
            font-weight: 600;
            transition: color 0.2s;
        }
        .nav-links a:hover {
            color: var(--text-main);
        }
        .btn-cta {
            background: linear-gradient(135deg, var(--primary), #8B5CF6);
            color: #FFF;
            padding: 0.65rem 1.4rem;
            border-radius: 9999px;
            font-weight: 700;
            font-size: 0.9rem;
            border: none;
            cursor: pointer;
            box-shadow: 0 4px 14px var(--primary-glow);
            transition: transform 0.2s, box-shadow 0.2s;
            text-decoration: none;
            display: inline-block;
        }
        .btn-cta:hover {
            transform: translateY(-2px);
            box-shadow: 0 6px 20px var(--primary-glow);
        }
        /* Hero Section */
        .hero {
            padding: 5rem 2rem 4rem;
            text-align: center;
            max-width: 900px;
            margin: 0 auto;
            position: relative;
        }
        .badge {
            display: inline-flex;
            align-items: center;
            gap: 0.5rem;
            background: rgba(255, 255, 255, 0.05);
            border: 1px solid rgba(255, 255, 255, 0.1);
            padding: 0.4rem 1rem;
            border-radius: 9999px;
            font-size: 0.85rem;
            color: var(--text-muted);
            margin-bottom: 1.5rem;
        }
        .badge span {
            width: 8px;
            height: 8px;
            border-radius: 50%;
            background: #10B981;
            box-shadow: 0 0 10px #10B981;
        }
        .hero h1 {
            font-size: 3rem;
            font-weight: 800;
            letter-spacing: -0.02em;
            line-height: 1.15;
            margin-bottom: 1.25rem;
        }
        .hero h1 span {
            background: linear-gradient(135deg, var(--primary), #F43F5E);
            -webkit-background-clip: text;
            -webkit-text-fill-color: transparent;
        }
        .hero p {
            font-size: 1.2rem;
            color: var(--text-muted);
            margin-bottom: 2.25rem;
            max-width: 700px;
            margin-left: auto;
            margin-right: auto;
        }
        .hero-actions {
            display: flex;
            gap: 1rem;
            justify-content: center;
            flex-wrap: wrap;
        }
        .btn-secondary {
            background: rgba(255, 255, 255, 0.05);
            border: 1px solid rgba(255, 255, 255, 0.15);
            color: var(--text-main);
            padding: 0.65rem 1.4rem;
            border-radius: 9999px;
            font-weight: 600;
            font-size: 0.9rem;
            cursor: pointer;
            text-decoration: none;
            transition: background 0.2s;
        }
        .btn-secondary:hover {
            background: rgba(255, 255, 255, 0.1);
        }
        /* Features Grid */
        .features {
            max-width: 1100px;
            margin: 4rem auto;
            padding: 0 2rem;
        }
        .section-title {
            text-align: center;
            margin-bottom: 3rem;
        }
        .section-title h2 {
            font-size: 2.2rem;
            font-weight: 800;
            margin-bottom: 0.5rem;
        }
        .section-title p {
            color: var(--text-muted);
            font-size: 1.05rem;
        }
        .grid {
            display: grid;
            grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
            gap: 1.5rem;
        }
        .card {
            background: var(--surface);
            border: 1px solid rgba(255, 255, 255, 0.08);
            border-radius: 1.25rem;
            padding: 2rem;
            transition: transform 0.25s, border-color 0.25s;
        }
        .card:hover {
            transform: translateY(-4px);
            border-color: var(--primary);
        }
        .card-icon {
            width: 48px;
            height: 48px;
            border-radius: 12px;
            background: var(--primary-glow);
            color: var(--primary);
            display: flex;
            align-items: center;
            justify-content: center;
            font-size: 1.5rem;
            margin-bottom: 1.25rem;
        }
        .card h3 {
            font-size: 1.25rem;
            font-weight: 700;
            margin-bottom: 0.6rem;
        }
        .card p {
            color: var(--text-muted);
            font-size: 0.95rem;
        }
        /* Stats Showcase */
        .stats {
            background: linear-gradient(180deg, rgba(17, 24, 39, 0), rgba(17, 24, 39, 0.8) 50%, rgba(17, 24, 39, 0));
            padding: 4rem 2rem;
            margin: 4rem 0;
            border-top: 1px solid rgba(255, 255, 255, 0.05);
            border-bottom: 1px solid rgba(255, 255, 255, 0.05);
        }
        .stats-grid {
            max-width: 1000px;
            margin: 0 auto;
            display: grid;
            grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
            gap: 2rem;
            text-align: center;
        }
        .stat-item h4 {
            font-size: 2.8rem;
            font-weight: 800;
            color: var(--primary);
            margin-bottom: 0.25rem;
        }
        .stat-item p {
            color: var(--text-muted);
            font-size: 0.95rem;
            font-weight: 600;
        }
        /* Contact Form */
        .contact {
            max-width: 650px;
            margin: 4rem auto 6rem;
            padding: 2.5rem;
            background: var(--surface);
            border: 1px solid rgba(255, 255, 255, 0.08);
            border-radius: 1.5rem;
            text-align: center;
        }
        .contact h2 {
            font-size: 2rem;
            font-weight: 800;
            margin-bottom: 0.75rem;
        }
        .contact p {
            color: var(--text-muted);
            margin-bottom: 2rem;
        }
        .form-group {
            margin-bottom: 1.25rem;
            text-align: left;
        }
        .form-group label {
            display: block;
            font-size: 0.85rem;
            font-weight: 600;
            color: var(--text-muted);
            margin-bottom: 0.5rem;
        }
        .form-group input, .form-group textarea {
            width: 100%;
            padding: 0.85rem 1.1rem;
            border-radius: 0.75rem;
            background: rgba(0, 0, 0, 0.25);
            border: 1px solid var(--border);
            color: #FFF;
            font-size: 0.95rem;
            outline: none;
            transition: border-color 0.2s;
        }
        .form-group input:focus, .form-group textarea:focus {
            border-color: var(--primary);
        }
        /* Footer */
        footer {
            border-top: 1px solid rgba(255, 255, 255, 0.08);
            padding: 2.5rem 2rem;
            text-align: center;
            color: var(--text-muted);
            font-size: 0.85rem;
        }
        footer a {
            color: var(--primary);
            text-decoration: none;
        }
        @media (max-width: 768px) {
            .hero h1 { font-size: 2.2rem; }
            .nav-links { display: none; }
            nav { padding: 1rem 1.25rem; }
        }
    </style>
</head>
<body>
    <!-- Navbar -->
    <nav>
        <div class="nav-logo">
            <span>⚡</span> $title
        </div>
        <ul class="nav-links">
            <li><a href="#features">Features</a></li>
            <li><a href="#stats">Results</a></li>
            <li><a href="#contact">Contact</a></li>
        </ul>
        <a href="#contact" class="btn-cta">Get Started</a>
    </nav>

    <!-- Hero Section -->
    <section class="hero">
        <div class="badge">
            <span></span> 100% Autonomous & Modern Architecture
        </div>
        <h1>Empowering the Next Generation of <span>$title</span></h1>
        <p>Experience ultra-fast, modern, and beautifully crafted solutions designed to scale your business, brand, and digital identity with cutting-edge velocity.</p>
        <div class="hero-actions">
            <a href="#contact" class="btn-cta">Start Free Today</a>
            <a href="#features" class="btn-secondary">Explore Capabilities</a>
        </div>
    </section>

    <!-- Features -->
    <section class="features" id="features">
        <div class="section-title">
            <h2>Why Choose $title</h2>
            <p>Built from the ground up for speed, engagement, and exponential growth.</p>
        </div>
        <div class="grid">
            <div class="card">
                <div class="card-icon">🚀</div>
                <h3>Lightning Fast Execution</h3>
                <p>Engineered for high performance with instant loading, responsive mobile layouts, and zero friction.</p>
            </div>
            <div class="card">
                <div class="card-icon">🎯</div>
                <h3>Growth & Conversion Driven</h3>
                <p>Every element is optimized to turn visitors into loyal clients, supporters, and active customers.</p>
            </div>
            <div class="card">
                <div class="card-icon">🛡️</div>
                <h3>Modern Open Architecture</h3>
                <p>Clean, semantic HTML5 and CSS3 code with zero third-party tracking locks, 100% open and exportable.</p>
            </div>
        </div>
    </section>

    <!-- Stats -->
    <section class="stats" id="stats">
        <div class="stats-grid">
            <div class="stat-item">
                <h4>99.9%</h4>
                <p>Uptime & Reliability</p>
            </div>
            <div class="stat-item">
                <h4>10x</h4>
                <p>Faster Turnaround</p>
            </div>
            <div class="stat-item">
                <h4>24/7</h4>
                <p>Automated Operations</p>
            </div>
        </div>
    </section>

    <!-- Contact Form -->
    <section class="contact" id="contact">
        <h2>Ready to Connect?</h2>
        <p>Drop a message and let's bring your creative vision to reality.</p>
        <form onsubmit="event.preventDefault(); alert('Thank you! Your message has been received.');">
            <div class="form-group">
                <label>Your Name</label>
                <input type="text" placeholder="e.g. Sajjat Hossain" required>
            </div>
            <div class="form-group">
                <label>Email Address</label>
                <input type="email" placeholder="you@example.com" required>
            </div>
            <div class="form-group">
                <label>Project Details / Message</label>
                <textarea rows="4" placeholder="Tell us about what you want to build..." required></textarea>
            </div>
            <button type="submit" class="btn-cta" style="width: 100%; border-radius: 0.75rem; padding: 0.9rem;">Send Message</button>
        </form>
    </section>

    <!-- Footer -->
    <footer>
        <p>&copy; ${java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)} $title. All rights reserved. Powered autonomously by <a href="#">JARVIS</a>.</p>
    </footer>
</body>
</html>
        """.trimIndent()
    }
}
