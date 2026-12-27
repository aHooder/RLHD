/*
 * Copyright (c) 2018, Adam <Adam@sigterm.info>
 * Copyright (c) 2020 Abex
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 * ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package rs117.hd.opengl.shader;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.*;

import static org.lwjgl.opengl.GL33C.*;
import static rs117.hd.opengl.shader.ShaderIncludes.SHADER_DUMP_PATH;

@Slf4j
public class ShaderTemplate
{
	private final static String SHADER_TYPE_DEFINE =
		"#define VERTEX_SHADER " + GL_VERTEX_SHADER + '\n' +
		"#define FRAGMENT_SHADER " + GL_FRAGMENT_SHADER + '\n' +
		"#define GEOMETRY_SHADER " + GL_GEOMETRY_SHADER + '\n' +
		"#define COMPUTE_SHADER " + GL43C.GL_COMPUTE_SHADER + '\n' +
		"#define SHADER_TYPE ";

	private final Map<Integer, String> shaderTypePaths = new HashMap<>();

	public ShaderTemplate add(int type, String name) {
		shaderTypePaths.put(type, name);
		return this;
	}

	public ShaderTemplate remove(int type) {
		shaderTypePaths.remove(type);
		return this;
	}

	// Submission deliberately does not query compile/link status: those queries can block the driver.
	Compilation submit(ShaderIncludes includes) throws ShaderException, IOException {
		var compilation = new Compilation(shaderTypePaths.values().toArray(String[]::new));
		try {
			int i = 0;
			for (var entry : shaderTypePaths.entrySet()) {
				int shader = glCreateShader(entry.getKey());
				if (shader == 0)
					throw new ShaderException("Unable to create shader of type " + entry.getKey());
				compilation.shaders[i] = shader;
				var stageIncludes = includes.copy().addInclude("SHADER_TYPE", SHADER_TYPE_DEFINE + entry.getKey());
				compilation.includes[i] = stageIncludes;
				String source = stageIncludes.loadFile(entry.getValue());
				compilation.sources[i++] = source;
				glShaderSource(shader, source);
				glCompileShader(shader);
				glAttachShader(compilation.program, shader);
			}
			glLinkProgram(compilation.program);
			return compilation;
		} catch (ShaderException | IOException | RuntimeException | Error ex) {
			compilation.close();
			throw ex;
		}
	}

	static class Compilation implements AutoCloseable {
		private int program = glCreateProgram();
		private final String[] paths;
		private final int[] shaders;
		private final String[] sources;
		private final ShaderIncludes[] includes;
		final long started = System.nanoTime();

		Compilation(String[] paths) throws ShaderException {
			this.paths = paths;
			shaders = new int[paths.length];
			sources = new String[paths.length];
			includes = new ShaderIncludes[paths.length];
			if (program == 0)
				throw new ShaderException("Unable to create shader program");
		}

		boolean isComplete() {
			// ARB and KHR use the same token and query semantics.
			return glGetProgrami(program, KHRParallelShaderCompile.GL_COMPLETION_STATUS_KHR) == GL_TRUE;
		}

		int finish() throws ShaderException, IOException {
			for (int i = 0; i < shaders.length; i++) {
				if (glGetShaderi(shaders[i], GL_COMPILE_STATUS) != GL_TRUE)
					throw ShaderException.compileError(includes[i], sources[i], glGetShaderInfoLog(shaders[i]), paths[i]);
			}
			String combinedName = String.join(" + ", paths);
			if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE)
				throw ShaderException.compileError(includes[0], "// Linking " + combinedName, glGetProgramInfoLog(program), paths);

			if (SHADER_DUMP_PATH != null) {
				int[] numFormats = { 0 };
				glGetIntegerv(GL41C.GL_NUM_PROGRAM_BINARY_FORMATS, numFormats);
				if (numFormats[0] < 1) {
					log.error("OpenGL driver does not support any binary formats");
				} else {
					int[] size = { 0 };
					glGetProgramiv(program, GL41C.GL_PROGRAM_BINARY_LENGTH, size);

					int[] format = { 0 };
					ByteBuffer binary = BufferUtils.createByteBuffer(size[0]);
					GL41C.glGetProgramBinary(program, size, format, binary);

					SHADER_DUMP_PATH.resolve("binaries", combinedName + ".bin").mkdirs().writeByteBuffer(binary);
				}
			}
			for (int shader : shaders)
				glDetachShader(program, shader);
			int result = program;
			program = 0; // Ownership passes to ShaderProgram.
			return result;
		}

		@Override
		public void close() {
			// Deleting the program also detaches its shaders. Shader deletion may be deferred by GL.
			if (program != 0)
				glDeleteProgram(program);
			program = 0;
			for (int shader : shaders)
				if (shader != 0)
					glDeleteShader(shader);
		}
	}
}
