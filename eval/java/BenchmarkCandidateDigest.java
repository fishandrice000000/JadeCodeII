import com.jadecode.harness.verifier.FileSystemVerificationWorkspace;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** 用生产验收副本的摘要算法核对评测驱动保存的候选目录。 */
public final class BenchmarkCandidateDigest {
    /** 工具只提供命令行入口。 */
    private BenchmarkCandidateDigest() {
    }

    /**
     * 输出已复制到临时目录的候选内容摘要。该目录中没有服务状态文件。
     *
     * @param args 唯一参数为临时候选目录的路径
     * @throws IOException 无法读取候选中的文件时抛出
     * @throws InterruptedException 摘要计算被中断时抛出
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        Path candidate = Path.of(args[0]);
        FileSystemVerificationWorkspace workspace = new FileSystemVerificationWorkspace(candidate, List.of());
        System.out.println(workspace.contentDigest(candidate));
    }
}
