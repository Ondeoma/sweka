package sweka.api

import cats.effect.*
import cats.syntax.all.*
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.http.apache.ApacheHttpClient
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.{S3Client, S3Configuration}
import software.amazon.awssdk.services.s3.model.*

import java.io.InputStream
import java.net.URI
import java.nio.file.Path
import scala.jdk.CollectionConverters.*

/** 共用の S3 の設定（バケットを作る・消す権限が要る）. */
final case class S3Settings(endpoint: String, accessKey: String, secretKey: String, region: String = "us-east-1")

/**
 * 共用の S3 の操作（テストでは偽物に差し替える）: 環境ごとのバケットと、リリースの配布物（専用のバケットの中のオブジェクト）.
 * 消す操作は、無くてもエラーにしない.
 */
trait Buckets {
  def configured: Boolean
  def ensure(name: String): IO[Unit]

  /** バケットのポリシーで、鍵 keyId にこのバケットの中身の読み書きだけを許す（バケットの設定・削除は許さない）. */
  def allow(name: String, keyId: String): IO[Unit]

  /** 中身ごと消す. */
  def delete(name: String): IO[Unit]

  /** 名前が prefix で始まるバケット. */
  def list(prefix: String): IO[List[String]]

  /** ファイルをオブジェクトとして置く. */
  def putObject(bucket: String, key: String, file: Path): IO[Unit]

  /** オブジェクトの中身（無ければ None）. */
  def getObject(bucket: String, key: String): Resource[IO, Option[InputStream]]

  /** 名前が prefix で始まるオブジェクトを消す. */
  def deleteObjects(bucket: String, prefix: String): IO[Unit]
}

object Buckets {

  /** S3 が設定されていないとき（s3: true の環境は作れない）. */
  val none: Buckets = new Buckets {
    def configured = false
    def ensure(name: String) = IO.raiseError(new IllegalStateException("S3（S3_ENDPOINT など）が設定されていません"))
    def allow(name: String, keyId: String) = ensure(name)
    def delete(name: String) = IO.unit
    def list(prefix: String) = IO.pure(Nil)
    def putObject(bucket: String, key: String, file: Path) = ensure(bucket)
    def getObject(bucket: String, key: String) = Resource.pure(None)
    def deleteObjects(bucket: String, prefix: String) = IO.unit
  }

  /**
   * AWS SDK で操作する（sbirds-lib の storage は 1 つのバケットの中身だけを扱い、バケットの作成・削除・一覧が無いため）.
   * パス形式（自前の S3 互換ストレージ向け）.
   */
  def s3(cfg: S3Settings): Resource[IO, Buckets] =
    Resource.fromAutoCloseable(IO.blocking {
      S3Client.builder()
        .endpointOverride(URI.create(cfg.endpoint))
        .region(Region.of(cfg.region))
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(cfg.accessKey, cfg.secretKey)))
        .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
        .httpClientBuilder(ApacheHttpClient.builder())
        .build()
    }).map(new S3Buckets(_))

  /** 環境のアプリの鍵に許す操作（中身の読み書きと一覧・CORS. バケットのポリシー・削除などは許さない）. */
  val PreviewActions: List[String] = List(
    "s3:GetObject",
    "s3:GetObjectVersion",
    "s3:PutObject",
    "s3:DeleteObject",
    "s3:DeleteObjectVersion",
    "s3:AbortMultipartUpload",
    "s3:ListMultipartUploadParts",
    "s3:ListBucket",
    "s3:ListBucketMultipartUploads",
    "s3:ListBucketVersions",
    "s3:GetBucketLocation",
    "s3:GetBucketCORS",
    "s3:PutBucketCORS"
  )

  /** バケット name の中身を、鍵 keyId にだけ許すポリシー（AWS のポリシーの JSON）. */
  def policy(name: String, keyId: String): String = {
    import io.circe.Json
    import io.circe.syntax.*
    Json.obj(
      "Version" -> "2012-10-17".asJson,
      "Statement" -> Json.arr(Json.obj(
        "Effect" -> "Allow".asJson,
        "Principal" -> Json.obj("AWS" -> List(keyId).asJson),
        "Action" -> PreviewActions.asJson,
        "Resource" -> List(s"arn:aws:s3:::$name", s"arn:aws:s3:::$name/*").asJson
      ))
    ).noSpaces
  }

  private final class S3Buckets(client: S3Client) extends Buckets {
    def configured = true

    def ensure(name: String): IO[Unit] = IO.blocking {
      try { client.headBucket(HeadBucketRequest.builder().bucket(name).build()); () }
      catch {
        case e: S3Exception if e.statusCode == 404 =>
          client.createBucket(CreateBucketRequest.builder().bucket(name).build()); ()
      }
    }

    def allow(name: String, keyId: String): IO[Unit] = IO.blocking {
      client.putBucketPolicy(PutBucketPolicyRequest.builder().bucket(name).policy(policy(name, keyId)).build()); ()
    }

    def delete(name: String): IO[Unit] = IO.blocking {
      try {
        // 中身を消してからバケットを消す（1000 件ずつ）
        var more = true
        while (more) {
          val objs = client.listObjectsV2(ListObjectsV2Request.builder().bucket(name).maxKeys(1000).build()).contents()
            .asScala.toList
          objs.foreach(o => client.deleteObject(DeleteObjectRequest.builder().bucket(name).key(o.key()).build()))
          more = objs.nonEmpty
        }
        client.deleteBucket(DeleteBucketRequest.builder().bucket(name).build())
        ()
      } catch { case e: S3Exception if e.statusCode == 404 => () }
    }

    def list(prefix: String): IO[List[String]] =
      IO.blocking(client.listBuckets().buckets().asScala.toList.map(_.name()).filter(_.startsWith(prefix)))

    def putObject(bucket: String, key: String, file: Path): IO[Unit] =
      ensure(bucket) *> IO.blocking {
        client.putObject(PutObjectRequest.builder().bucket(bucket).key(key).build(), RequestBody.fromFile(file)); ()
      }

    def getObject(bucket: String, key: String): Resource[IO, Option[InputStream]] =
      Resource.make(IO.blocking {
        try Some(client.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build()): InputStream)
        catch { case e: S3Exception if e.statusCode == 404 => None }
      })(_.traverse_(in => IO.blocking(in.close())))

    def deleteObjects(bucket: String, prefix: String): IO[Unit] = IO.blocking {
      try {
        var more = true
        while (more) {
          val objs = client.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).maxKeys(1000)
            .build()).contents().asScala.toList
          objs.foreach(o => client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(o.key()).build()))
          more = objs.nonEmpty
        }
      } catch { case e: S3Exception if e.statusCode == 404 => () }
    }
  }
}
