package com.jarvis.assistant.orb

/**
 * Central catalog for all 27 Living Orb presets and 8 curated multi-orb combinations.
 * All presets render through the shared parameterized WebGL/Canvas2D engine.
 */
object OrbRegistry {

    const val DEFAULT_MAIN_ORB_ID = "orb_01_classic_blue_pulse"

    val presets: List<OrbPreset> = listOf(
        // Category A — Organic Particle Orbs
        OrbPreset(
            id = "orb_01_classic_blue_pulse",
            code = "Orb 01",
            name = "Classic Blue Pulse",
            category = OrbCategory.ORGANIC_PARTICLE,
            filterTags = setOf("organic_particle", "voice_ai", "default"),
            role = OrbBehaviorRole.PRIMARY_CORE,
            shortDescription = "Balanced holographic blue-violet particle sphere with calm radial pulse.",
            recommendedUsage = "Default central JARVIS intelligence core for everyday voice & assistant work.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.PARTICLE_SPHERE,
                deepHex = "#0B1E8C",
                primaryHex = "#2F6BFF",
                accentHex = "#38BDF8",
                secondaryHex = "#8B5CF6",
                ringCount = 2,
                deformationAmp = 0.055f,
                rotationFactor = 1.0f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_02_emerald_teal_core",
            code = "Orb 02",
            name = "Emerald Teal Core",
            category = OrbCategory.ORGANIC_PARTICLE,
            filterTags = setOf("organic_particle", "tool_nodes"),
            role = OrbBehaviorRole.TOOL_EXECUTOR,
            shortDescription = "High-energy emerald & mint particle shell emitting crisp kinetic luminosity.",
            recommendedUsage = "Active execution, verified health status, and responsive system telemetry.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.PARTICLE_SPHERE,
                deepHex = "#064E3B",
                primaryHex = "#10B981",
                accentHex = "#2DD4BF",
                secondaryHex = "#34D399",
                ringCount = 2,
                deformationAmp = 0.065f,
                rotationFactor = 1.15f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_03_amber_gold_flare",
            code = "Orb 03",
            name = "Amber Gold Flare",
            category = OrbCategory.ORGANIC_PARTICLE,
            filterTags = setOf("organic_particle", "knowledge_graph"),
            role = OrbBehaviorRole.REASONING_MESH,
            shortDescription = "Molten amber-gold organic plasma swirl with warm solar corona aura.",
            recommendedUsage = "Deep analytical thinking, synthesis, and high-priority cognitive synthesis.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.PARTICLE_SPHERE,
                deepHex = "#78350F",
                primaryHex = "#F59E0B",
                accentHex = "#FDE047",
                secondaryHex = "#FB923C",
                ringCount = 2,
                deformationAmp = 0.075f,
                rotationFactor = 1.25f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_04_coral_crimson_pulse",
            code = "Orb 04",
            name = "Coral Crimson Pulse",
            category = OrbCategory.ORGANIC_PARTICLE,
            filterTags = setOf("organic_particle", "tool_nodes"),
            role = OrbBehaviorRole.TASK_ORCHESTRATOR,
            shortDescription = "High-intensity coral & crimson plasma orb signaling urgency or alert states.",
            recommendedUsage = "Error diagnosis, urgent interruptions, security alerts, or bold crimson themes.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.PARTICLE_SPHERE,
                deepHex = "#7F1D1D",
                primaryHex = "#EF4444",
                accentHex = "#FB7185",
                secondaryHex = "#F97316",
                ringCount = 2,
                deformationAmp = 0.085f,
                rotationFactor = 1.35f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_05_cosmic_violet_cloud",
            code = "Orb 05",
            name = "Cosmic Violet Cloud",
            category = OrbCategory.ORGANIC_PARTICLE,
            filterTags = setOf("organic_particle", "memory_nodes"),
            role = OrbBehaviorRole.MEMORY_VAULT,
            shortDescription = "Nebulous violet-magenta particle cloud with dreamy stardust dispersion.",
            recommendedUsage = "Ambient reflection, creative brainstorming, and semantic memory recall.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.PARTICLE_SPHERE,
                deepHex = "#3B0764",
                primaryHex = "#8B5CF6",
                accentHex = "#E879F9",
                secondaryHex = "#6366F1",
                ringCount = 1,
                deformationAmp = 0.09f,
                rotationFactor = 0.85f,
                additiveGlow = true
            )
        ),

        // Category B — Audio & Waveform Orbs
        OrbPreset(
            id = "orb_06_liquid_membrane",
            code = "Orb 06",
            name = "Liquid Membrane",
            category = OrbCategory.AUDIO_WAVEFORM,
            filterTags = setOf("audio_waveform", "voice_ai"),
            role = OrbBehaviorRole.VOICE_WAVEFORM,
            shortDescription = "Iridescent glass bubble membrane enclosing reactive holographic particles.",
            recommendedUsage = "Voice-first conversations with organic morphing membrane response.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.LIQUID_MEMBRANE,
                deepHex = "#1E1B4B",
                primaryHex = "#60A5FA",
                accentHex = "#34D399",
                secondaryHex = "#C084FC",
                ringCount = 1,
                deformationAmp = 0.14f,
                rotationFactor = 0.9f,
                additiveGlow = true,
                hasMembrane = true
            )
        ),
        OrbPreset(
            id = "orb_07_ocean_wave_sphere",
            code = "Orb 07",
            name = "Ocean Wave Sphere",
            category = OrbCategory.AUDIO_WAVEFORM,
            filterTags = setOf("audio_waveform", "voice_ai"),
            role = OrbBehaviorRole.VOICE_WAVEFORM,
            shortDescription = "Flowing oceanic cyan-cobalt wave crests undulating synchronously across the sphere.",
            recommendedUsage = "Smooth continuous voice streaming & real-time speech cadence tracking.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.WAVE_RIBBON,
                deepHex = "#0C4A6E",
                primaryHex = "#0EA5E9",
                accentHex = "#22D3EE",
                secondaryHex = "#3B82F6",
                ringCount = 2,
                deformationAmp = 0.12f,
                rotationFactor = 1.0f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_08_solar_sound_wave",
            code = "Orb 08",
            name = "Solar Sound Wave",
            category = OrbCategory.AUDIO_WAVEFORM,
            filterTags = setOf("audio_waveform", "voice_ai"),
            role = OrbBehaviorRole.VOICE_WAVEFORM,
            shortDescription = "Sculpted golden acoustic cresting sheets folding cleanly around a dark void core.",
            recommendedUsage = "Rich vocal playback & dramatic acoustic harmonic visualization.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.WAVE_RIBBON,
                deepHex = "#451A03",
                primaryHex = "#F59E0B",
                accentHex = "#FDE68A",
                secondaryHex = "#EA580C",
                ringCount = 1,
                deformationAmp = 0.16f,
                rotationFactor = 1.1f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_09_sunset_spectrum_ribbon",
            code = "Orb 09",
            name = "Sunset Spectrum Ribbon",
            category = OrbCategory.AUDIO_WAVEFORM,
            filterTags = setOf("audio_waveform", "voice_ai"),
            role = OrbBehaviorRole.VOICE_WAVEFORM,
            shortDescription = "Translucent magenta-gold silk sound ribbons cresting dynamically with vocal timbre.",
            recommendedUsage = "Expressive TTS output, music reactivity, and sunset UI aesthetics.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.WAVE_RIBBON,
                deepHex = "#4A044E",
                primaryHex = "#EC4899",
                accentHex = "#FDE047",
                secondaryHex = "#A855F7",
                ringCount = 2,
                deformationAmp = 0.15f,
                rotationFactor = 0.95f,
                additiveGlow = true,
                hasMembrane = true
            )
        ),
        OrbPreset(
            id = "orb_10_radial_eq_burst",
            code = "Orb 10",
            name = "Radial EQ Burst",
            category = OrbCategory.AUDIO_WAVEFORM,
            filterTags = setOf("audio_waveform", "voice_ai"),
            role = OrbBehaviorRole.VOICE_WAVEFORM,
            shortDescription = "360-degree frequency-reactive radial particle equalizer rays pulsing outward.",
            recommendedUsage = "Live microphone & playback spectrum monitoring.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.RADIAL_EQ,
                deepHex = "#1E1B4B",
                primaryHex = "#38BDF8",
                accentHex = "#F472B6",
                secondaryHex = "#818CF8",
                ringCount = 3,
                deformationAmp = 0.18f,
                rotationFactor = 1.2f,
                additiveGlow = true
            )
        ),

        // Category C — Geometric & Energy Orbs
        OrbPreset(
            id = "orb_11_dual_tone_energy",
            code = "Orb 11",
            name = "Dual-Tone Energy",
            category = OrbCategory.GEOMETRIC_ENERGY,
            filterTags = setOf("geometric_energy", "voice_ai"),
            role = OrbBehaviorRole.PRIMARY_CORE,
            shortDescription = "Split-polarity cyan & magenta kinetic particle shell inside dual gyro rings.",
            recommendedUsage = "Multimodal input/output balance between user voice and AI synthesis.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.AURORA_RING,
                deepHex = "#172554",
                primaryHex = "#06B6D4",
                accentHex = "#EC4899",
                secondaryHex = "#6366F1",
                ringCount = 3,
                deformationAmp = 0.08f,
                rotationFactor = 1.3f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_12_aurora_plasma_ring",
            code = "Orb 12",
            name = "Aurora Plasma Ring",
            category = OrbCategory.GEOMETRIC_ENERGY,
            filterTags = setOf("geometric_energy", "audio_waveform"),
            role = OrbBehaviorRole.ASSET_STUDIO,
            shortDescription = "Shimmering northern-lights plasma torus & spectral ribbon veil.",
            recommendedUsage = "Ambient standby elegance & creative studio generation tasks.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.AURORA_RING,
                deepHex = "#064E3B",
                primaryHex = "#2DD4BF",
                accentHex = "#A78BFA",
                secondaryHex = "#38BDF8",
                ringCount = 3,
                deformationAmp = 0.10f,
                rotationFactor = 1.0f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_13_pink_gold_nebula",
            code = "Orb 13",
            name = "Pink-Gold Nebula",
            category = OrbCategory.GEOMETRIC_ENERGY,
            filterTags = setOf("geometric_energy", "organic_particle"),
            role = OrbBehaviorRole.ASSET_STUDIO,
            shortDescription = "Luminous rose-gold & champagne nebula filament shell with bokeh sparks.",
            recommendedUsage = "Creative media synthesis, video studio workflows, and warm aesthetic mode.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.AURORA_RING,
                deepHex = "#500724",
                primaryHex = "#F472B6",
                accentHex = "#FBBF24",
                secondaryHex = "#FB7185",
                ringCount = 2,
                deformationAmp = 0.09f,
                rotationFactor = 0.9f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_14_minimal_geodesic",
            code = "Orb 14",
            name = "Minimal Geodesic",
            category = OrbCategory.GEOMETRIC_ENERGY,
            filterTags = setOf("geometric_energy", "network"),
            role = OrbBehaviorRole.REASONING_MESH,
            shortDescription = "Crisp architectural geodesic wireframe lattice with luminous node vertices.",
            recommendedUsage = "Low-distraction precision mode, battery-conscious holographic UI.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.GEODESIC_WIRE,
                deepHex = "#0F172A",
                primaryHex = "#38BDF8",
                accentHex = "#E0F2FE",
                secondaryHex = "#64748B",
                ringCount = 1,
                deformationAmp = 0.03f,
                rotationFactor = 0.8f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),
        OrbPreset(
            id = "orb_15_golden_sunburst",
            code = "Orb 15",
            name = "Golden Sunburst",
            category = OrbCategory.GEOMETRIC_ENERGY,
            filterTags = setOf("geometric_energy", "network"),
            role = OrbBehaviorRole.PRIMARY_CORE,
            shortDescription = "Radiant faceted golden network sphere with an intense horizontal star flare.",
            recommendedUsage = "High-energy command centerpiece with ambient constellation dust.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.SOLAR_FLARE,
                deepHex = "#451A03",
                primaryHex = "#F59E0B",
                accentHex = "#FEF08A",
                secondaryHex = "#F97316",
                ringCount = 2,
                deformationAmp = 0.04f,
                rotationFactor = 0.95f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),

        // Category D — Multi-Node & Network Orbs
        OrbPreset(
            id = "orb_16_violet_constellation",
            code = "Orb 16",
            name = "Violet Constellation",
            category = OrbCategory.MULTI_NODE_NETWORK,
            filterTags = setOf("network", "knowledge_graph"),
            role = OrbBehaviorRole.REASONING_MESH,
            shortDescription = "Luminous violet-cyan triangulated constellation sphere with brilliant core flare.",
            recommendedUsage = "Multi-source synthesis, cross-document reasoning, and satellite graph hubs.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.CONSTELLATION_WEB,
                deepHex = "#1E1B4B",
                primaryHex = "#6366F1",
                accentHex = "#38BDF8",
                secondaryHex = "#C084FC",
                ringCount = 2,
                deformationAmp = 0.05f,
                rotationFactor = 1.05f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),
        OrbPreset(
            id = "orb_17_golden_synapse",
            code = "Orb 17",
            name = "Golden Synapse",
            category = OrbCategory.MULTI_NODE_NETWORK,
            filterTags = setOf("network", "knowledge_graph", "memory_nodes"),
            role = OrbBehaviorRole.REASONING_MESH,
            shortDescription = "Organic golden neuron nucleus radiating sinuous dendritic filaments to an outer web.",
            recommendedUsage = "Associative memory linking & live reasoning path formation.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.SYNAPSE_NUCLEUS,
                deepHex = "#062C22",
                primaryHex = "#F59E0B",
                accentHex = "#FDE68A",
                secondaryHex = "#D97706",
                ringCount = 1,
                deformationAmp = 0.04f,
                rotationFactor = 0.75f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),
        OrbPreset(
            id = "orb_18_neural_mesh",
            code = "Orb 18",
            name = "Neural Mesh",
            category = OrbCategory.MULTI_NODE_NETWORK,
            filterTags = setOf("network", "knowledge_graph"),
            role = OrbBehaviorRole.REASONING_MESH,
            shortDescription = "Electric aqua cortical neural folds framed by floating holographic mesh shards.",
            recommendedUsage = "LLM reasoning, planning, and live AI model cognition.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.NEURAL_CORTEX,
                deepHex = "#042F2E",
                primaryHex = "#14B8A6",
                accentHex = "#5EEAD4",
                secondaryHex = "#22D3EE",
                ringCount = 2,
                deformationAmp = 0.08f,
                rotationFactor = 0.9f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),
        OrbPreset(
            id = "orb_19_cyan_network_cluster",
            code = "Orb 19",
            name = "Cyan Network Cluster",
            category = OrbCategory.MULTI_NODE_NETWORK,
            filterTags = setOf("network", "tool_nodes"),
            role = OrbBehaviorRole.TASK_ORCHESTRATOR,
            shortDescription = "Multi-node cybernetic cyan packet cluster with synchronized inter-node relays.",
            recommendedUsage = "Device automation pipelines, app routing, & multi-step task coordination.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.CONSTELLATION_WEB,
                deepHex = "#083344",
                primaryHex = "#06B6D4",
                accentHex = "#67E8F9",
                secondaryHex = "#3B82F6",
                ringCount = 2,
                deformationAmp = 0.05f,
                rotationFactor = 1.25f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),

        // Category E — AI Knowledge & System Orbs
        OrbPreset(
            id = "orb_20_knowledge_core",
            code = "Orb 20",
            name = "Knowledge Core",
            category = OrbCategory.AI_KNOWLEDGE_SYSTEM,
            filterTags = setOf("knowledge_graph", "network"),
            role = OrbBehaviorRole.PRIMARY_CORE,
            shortDescription = "Radiant golden-blue central nucleus extending live knowledge conduits outward.",
            recommendedUsage = "Knowledge Graph hub displaying connected documents, searches, and memories.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.KNOWLEDGE_RAYS,
                deepHex = "#0F172A",
                primaryHex = "#FBBF24",
                accentHex = "#60A5FA",
                secondaryHex = "#FEF08A",
                ringCount = 2,
                deformationAmp = 0.045f,
                rotationFactor = 0.9f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_21_memory_node",
            code = "Orb 21",
            name = "Memory Node",
            category = OrbCategory.AI_KNOWLEDGE_SYSTEM,
            filterTags = setOf("memory_nodes", "knowledge_graph"),
            role = OrbBehaviorRole.MEMORY_VAULT,
            shortDescription = "Indigo-violet mnemonic core with twin associative recall rings.",
            recommendedUsage = "Satellite or Main orb during personal memory retrieval & Room recall.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.PARTICLE_SPHERE,
                deepHex = "#2E1065",
                primaryHex = "#9333EA",
                accentHex = "#C084FC",
                secondaryHex = "#6366F1",
                ringCount = 2,
                deformationAmp = 0.05f,
                rotationFactor = 0.85f,
                additiveGlow = true
            )
        ),
        OrbPreset(
            id = "orb_22_web_search_node",
            code = "Orb 22",
            name = "Web Search Node",
            category = OrbCategory.AI_KNOWLEDGE_SYSTEM,
            filterTags = setOf("knowledge_graph", "network"),
            role = OrbBehaviorRole.WEB_RESEARCH,
            shortDescription = "Electric sky-blue orbital scanner node with external packet sweep rings.",
            recommendedUsage = "Specialized satellite orb when browsing, searching Chrome, or fetching live data.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.HOLO_GLOBE,
                deepHex = "#0C4A6E",
                primaryHex = "#3B82F6",
                accentHex = "#38BDF8",
                secondaryHex = "#93C5FD",
                ringCount = 3,
                deformationAmp = 0.04f,
                rotationFactor = 1.35f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),
        OrbPreset(
            id = "orb_23_tool_agent_node",
            code = "Orb 23",
            name = "Tool Agent Node",
            category = OrbCategory.AI_KNOWLEDGE_SYSTEM,
            filterTags = setOf("tool_nodes", "network"),
            role = OrbBehaviorRole.TOOL_EXECUTOR,
            shortDescription = "Crisp neon emerald & cyan hexagonal execution hub with counter-rotating rings.",
            recommendedUsage = "Specialized satellite orb representing active Android tool & accessibility actions.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.GEODESIC_WIRE,
                deepHex = "#022C22",
                primaryHex = "#10B981",
                accentHex = "#22D3EE",
                secondaryHex = "#6EE7B7",
                ringCount = 2,
                deformationAmp = 0.04f,
                rotationFactor = 1.4f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),

        // Category F — Advanced Knowledge Orbs
        OrbPreset(
            id = "orb_24_holographic_globe",
            code = "Orb 24",
            name = "Holographic Globe",
            category = OrbCategory.ADVANCED_KNOWLEDGE,
            filterTags = setOf("knowledge_graph", "geometric_energy"),
            role = OrbBehaviorRole.WEB_RESEARCH,
            shortDescription = "Global latitude-longitude holographic sphere with beacon telemetry markers.",
            recommendedUsage = "World knowledge, weather/location grounding, and holographic command decks.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.HOLO_GLOBE,
                deepHex = "#082F49",
                primaryHex = "#0284C7",
                accentHex = "#38BDF8",
                secondaryHex = "#A5F3FC",
                ringCount = 2,
                deformationAmp = 0.025f,
                rotationFactor = 0.9f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),
        OrbPreset(
            id = "orb_25_quantum_lattice",
            code = "Orb 25",
            name = "Quantum Lattice",
            category = OrbCategory.ADVANCED_KNOWLEDGE,
            filterTags = setOf("geometric_energy", "knowledge_graph"),
            role = OrbBehaviorRole.REASONING_MESH,
            shortDescription = "Nested counter-rotating polyhedral quantum interference lattice & bright core.",
            recommendedUsage = "Complex multi-step problem solving & deterministic logic planning.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.QUANTUM_LATTICE,
                deepHex = "#1E1B4B",
                primaryHex = "#6366F1",
                accentHex = "#22D3EE",
                secondaryHex = "#F472B6",
                ringCount = 3,
                deformationAmp = 0.05f,
                rotationFactor = 1.3f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),
        OrbPreset(
            id = "orb_26_cosmic_web",
            code = "Orb 26",
            name = "Cosmic Web",
            category = OrbCategory.ADVANCED_KNOWLEDGE,
            filterTags = setOf("network", "knowledge_graph"),
            role = OrbBehaviorRole.MEMORY_VAULT,
            shortDescription = "Deep-space filamentary constellation connecting distant knowledge clusters.",
            recommendedUsage = "Large-scale knowledge graph exploration & cross-session memory synthesis.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.CONSTELLATION_WEB,
                deepHex = "#090D16",
                primaryHex = "#8B5CF6",
                accentHex = "#38BDF8",
                secondaryHex = "#F59E0B",
                ringCount = 2,
                deformationAmp = 0.06f,
                rotationFactor = 0.8f,
                additiveGlow = true,
                hasWireframe = true
            )
        ),
        OrbPreset(
            id = "orb_27_living_galaxy",
            code = "Orb 27",
            name = "Living Galaxy",
            category = OrbCategory.ADVANCED_KNOWLEDGE,
            filterTags = setOf("organic_particle", "knowledge_graph"),
            role = OrbBehaviorRole.PRIMARY_CORE,
            shortDescription = "Spiral accretion galaxy of thousands of stars orbiting a radiant singularity.",
            recommendedUsage = "Flagship futuristic centerpiece for expansive intelligence & creativity.",
            visualSpec = OrbVisualSpec(
                mode = OrbVisualMode.GALAXY_DISK,
                deepHex = "#1E1B4B",
                primaryHex = "#60A5FA",
                accentHex = "#FDE047",
                secondaryHex = "#E879F9",
                ringCount = 2,
                deformationAmp = 0.05f,
                rotationFactor = 1.15f,
                additiveGlow = true
            )
        )
    )

    val combinations: List<OrbCombinationPreset> = listOf(
        OrbCombinationPreset(
            id = "combo_classic_jarvis",
            name = "Classic JARVIS",
            description = "Signature holographic blue core backed by Memory & Tool Execution satellites.",
            mainOrbId = "orb_01_classic_blue_pulse",
            satelliteOrbIds = listOf("orb_21_memory_node", "orb_23_tool_agent_node"),
            categoryBadge = "Signature"
        ),
        OrbCombinationPreset(
            id = "combo_neural_intelligence",
            name = "Neural Intelligence",
            description = "Cortical neural mesh paired with Golden Synapse, Knowledge Core, & Memory Vault.",
            mainOrbId = "orb_18_neural_mesh",
            satelliteOrbIds = listOf("orb_17_golden_synapse", "orb_20_knowledge_core", "orb_21_memory_node"),
            categoryBadge = "Cognition"
        ),
        OrbCombinationPreset(
            id = "combo_voice_reactive",
            name = "Voice Reactive",
            description = "Iridescent Liquid Membrane core flanked by Sunset Spectrum & Radial EQ satellites.",
            mainOrbId = "orb_06_liquid_membrane",
            satelliteOrbIds = listOf("orb_09_sunset_spectrum_ribbon", "orb_10_radial_eq_burst"),
            categoryBadge = "Audio"
        ),
        OrbCombinationPreset(
            id = "combo_knowledge_explorer",
            name = "Knowledge Explorer",
            description = "Central Knowledge Core radiating tendrils to Web Search, Memory, & Cosmic Web.",
            mainOrbId = "orb_20_knowledge_core",
            satelliteOrbIds = listOf("orb_22_web_search_node", "orb_21_memory_node", "orb_26_cosmic_web"),
            categoryBadge = "Research"
        ),
        OrbCombinationPreset(
            id = "combo_deep_reasoning",
            name = "Deep Reasoning",
            description = "Quantum Lattice surrounded by Constellation, Neural Mesh, & Knowledge nodes.",
            mainOrbId = "orb_25_quantum_lattice",
            satelliteOrbIds = listOf("orb_16_violet_constellation", "orb_18_neural_mesh", "orb_20_knowledge_core"),
            categoryBadge = "Reasoning"
        ),
        OrbCombinationPreset(
            id = "combo_autonomous_agent",
            name = "Autonomous Agent",
            description = "Tool Agent hub orchestrating Cyan Relay Cluster, Web Search, & Memory recalls.",
            mainOrbId = "orb_23_tool_agent_node",
            satelliteOrbIds = listOf("orb_19_cyan_network_cluster", "orb_22_web_search_node", "orb_21_memory_node"),
            categoryBadge = "Automation"
        ),
        OrbCombinationPreset(
            id = "combo_multimodal",
            name = "Multimodal Intelligence",
            description = "Dual-Tone Energy core bridging Membrane audio, Synapse reasoning, & Living Galaxy.",
            mainOrbId = "orb_11_dual_tone_energy",
            satelliteOrbIds = listOf("orb_06_liquid_membrane", "orb_17_golden_synapse", "orb_27_living_galaxy"),
            categoryBadge = "Multimodal"
        ),
        OrbCombinationPreset(
            id = "combo_holographic_command",
            name = "Holographic Command Center",
            description = "Holographic Globe commanding Golden Sunburst, Cyan Cluster, & Tool Agent relays.",
            mainOrbId = "orb_24_holographic_globe",
            satelliteOrbIds = listOf("orb_15_golden_sunburst", "orb_19_cyan_network_cluster", "orb_23_tool_agent_node"),
            categoryBadge = "Command"
        )
    )

    private val byId: Map<String, OrbPreset> = presets.associateBy { it.id }

    fun getById(id: String?): OrbPreset = byId[id] ?: byId.getValue(DEFAULT_MAIN_ORB_ID)

    fun findByIdOrNull(id: String?): OrbPreset? = id?.let { byId[it] }

    fun getCombinationById(id: String?): OrbCombinationPreset? =
        combinations.firstOrNull { it.id.equals(id, ignoreCase = true) }

    fun filterPresets(
        tab: OrbFilterTab,
        query: String,
        favoriteIds: Set<String>
    ): List<OrbPreset> {
        val normalizedQuery = query.trim().lowercase()
        val tabFiltered = when (tab) {
            OrbFilterTab.ALL, OrbFilterTab.CUSTOM_PRESETS -> presets
            OrbFilterTab.FAVORITES -> presets.filter { it.id in favoriteIds }
            else -> presets.filter { it.category.id == tab.id || tab.id in it.filterTags }
        }
        if (normalizedQuery.isBlank()) return tabFiltered
        return tabFiltered.filter { preset ->
            preset.name.lowercase().contains(normalizedQuery) ||
                preset.code.lowercase().contains(normalizedQuery) ||
                preset.shortDescription.lowercase().contains(normalizedQuery) ||
                preset.category.displayName.lowercase().contains(normalizedQuery) ||
                preset.role.label.lowercase().contains(normalizedQuery)
        }
    }
}
