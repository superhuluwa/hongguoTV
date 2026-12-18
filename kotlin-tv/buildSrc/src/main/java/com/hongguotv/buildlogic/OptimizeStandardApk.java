// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.buildlogic;

import com.android.build.api.artifact.ArtifactTransformationRequest;
import java.io.File;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;
import org.gradle.work.DisableCachingByDefault;

/** 在标准发行包交付前无损重压、重新对齐并沿用正式签名，不改变 AGP 的制品元数据。 */
@DisableCachingByDefault(because = "正式签名凭据独立于构建缓存，每次交付重新签名")
public abstract class OptimizeStandardApk extends DefaultTask {
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getInputApks();

    @OutputDirectory
    public abstract DirectoryProperty getOutputApks();

    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getOptimizerDirectory();

    @Internal
    public abstract Property<ArtifactTransformationRequest<OptimizeStandardApk>> getTransformationRequest();

    @Internal
    public abstract DirectoryProperty getBuildToolsDirectory();

    @Internal
    public abstract DirectoryProperty getWheelCacheDirectory();

    @Input
    public abstract Property<Integer> getMinimumSdk();

    @Internal
    public abstract RegularFileProperty getKeyStoreFile();

    @Internal
    public abstract Property<String> getKeyAlias();

    @Internal
    public abstract Property<String> getStorePassword();

    @Internal
    public abstract Property<String> getKeyPassword();

    @Inject
    protected abstract ExecOperations getExecOperations();

    public OptimizeStandardApk() {
        // 签名口令不参与任务输入快照，避免凭据变化后复用旧签名产物。
        getOutputs().upToDateWhen(task -> false);
    }

    @TaskAction
    public void optimize() {
        getExecOperations().exec(spec -> {
            spec.commandLine(
                    "python3", "-u", getOptimizerDirectory().file("optimize.py").get().getAsFile(),
                    "--input-dir", getInputApks().get().getAsFile(),
                    "--output-dir", getOutputApks().get().getAsFile(),
                    "--build-tools", getBuildToolsDirectory().get().getAsFile(),
                    "--wheel-cache", getWheelCacheDirectory().get().getAsFile(),
                    "--min-sdk", getMinimumSdk().get(),
                    "--keystore", getKeyStoreFile().get().getAsFile(),
                    "--key-alias", getKeyAlias().get());
            // 口令仅经子进程环境交给 apksigner，不放入命令参数或制品文件。
            spec.environment("HONGGUOTV_OPTIMIZER_STORE_PASSWORD", getStorePassword().get());
            spec.environment("HONGGUOTV_OPTIMIZER_KEY_PASSWORD", getKeyPassword().get());
        });
        // 脚本处理单一通用 APK；通过 AGP 登记最终文件并由它生成正式制品元数据。
        getTransformationRequest().get().submit(this, artifact ->
                getOutputApks().file(new File(artifact.getOutputFile()).getName()).get().getAsFile());
    }
}
