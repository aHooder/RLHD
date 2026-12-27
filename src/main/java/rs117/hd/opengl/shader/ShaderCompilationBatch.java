package rs117.hd.opengl.shader;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.lwjgl.opengl.ARBParallelShaderCompile;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.opengl.KHRParallelShaderCompile;

import static rs117.hd.HdPlugin.PROCESSOR_COUNT;

/** All GL calls stay on the context thread; the driver schedules the compiler workers. */
@Slf4j
public class ShaderCompilationBatch implements AutoCloseable {
	@Getter
	private final ShaderIncludes includes;
	private final List<ShaderProgram> programs = new ArrayList<>();
	private boolean finished;

	public ShaderCompilationBatch(ShaderIncludes includes, GLCapabilities caps, boolean enabled) {
		this.includes = includes;
		// Leave CPU capacity for rendering while specialized variants compile in the background.
		int compilerThreads = enabled ? Math.max(1, PROCESSOR_COUNT / 4) : 0;
		if (caps.GL_KHR_parallel_shader_compile) {
			KHRParallelShaderCompile.glMaxShaderCompilerThreadsKHR(compilerThreads);
		} else if (caps.GL_ARB_parallel_shader_compile) {
			ARBParallelShaderCompile.glMaxShaderCompilerThreadsARB(compilerThreads);
		} else {
			enabled = false;
			compilerThreads = 0;
		}
		log.debug("Parallel shader compilation: {}, requested compiler threads: {} (KHR: {}, ARB: {})", enabled, compilerThreads,
			caps.GL_KHR_parallel_shader_compile, caps.GL_ARB_parallel_shader_compile);
		if (enabled)
			includes.compilationBatch = this;
	}

	void add(ShaderProgram program) {
		programs.add(program);
	}

	// Program completion is the only progress reported by ARB/KHR; individual programs
	// can take very different amounts of time. This is a work count, not a time estimate.
	public float getProgress() {
		int ready = 0;
		for (var program : programs)
			if (program.isCompilationReady())
				ready++;
		return programs.isEmpty() ? 1 : (float) ready / programs.size();
	}

	public void finish() throws ShaderException, IOException {
		for (var program : programs)
			program.finishOrUseFallback();
		finished = true;
	}

	@Override
	public void close() {
		includes.compilationBatch = null;
		if (!finished)
			for (var program : programs)
				program.destroy();
		programs.clear();
	}
}
