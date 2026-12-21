/*
 * Copyright 2026 the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package zio.http.endpoint.openapi

import scala.collection.mutable
import scala.util.control.NonFatal

import zio.blocks.chunk.{Chunk, ChunkMap}
import zio.blocks.docs.{Doc, Parser}
import zio.blocks.endpoint.{AuthType, CodecKind, Endpoint, HttpCodec, PathCodec, SegmentCodec}
import zio.blocks.mediatype.{MediaType => BlockMediaType}
import zio.blocks.openapi.*
import zio.blocks.schema.Schema
import zio.blocks.schema.json.Json
import zio.http.{Method, Status}

/**
 * Generates an [[zio.blocks.openapi.OpenAPI]] document from
 * [[zio.blocks.endpoint.Endpoint]] values.
 *
 * The generator walks the endpoint description directly: its
 * [[zio.blocks.endpoint.RoutePattern]] method and path (path captures become
 * OpenAPI path parameters), input codec tree (query and header parameters,
 * request body media types and schema), output and error codec trees (status
 * codes, response headers, media types, schemas), documentation and tags, and
 * [[AuthType]] security schemes. Output is deterministic: paths, methods,
 * parameters, media types, response statuses, components and security schemes
 * are sorted.
 *
 * {{{
 * import zio.blocks.endpoint.{Endpoint, RoutePattern}
 * import zio.blocks.schema.Schema
 * import zio.http.endpoint.openapi.OpenApiGen
 * import zio.http.{Method, Status}
 *
 * val getNote =
 *   Endpoint(RoutePattern(Method.GET, "/notes"))
 *     .query("limit", Schema[Int])
 *     .out(Schema[String])
 *     .outError(Status.NotFound, Schema[String])
 *
 * val api  = OpenApiGen.fromEndpoints(getNote)
 * val json = OpenApiGen.toJsonString(api)
 * }}}
 */
object OpenApiGen {

  /** OpenAPI Specification version emitted by the generator. */
  val OpenApiVersion: String = "3.1.0"

  /** Default document title used by `fromEndpoints`. */
  val DefaultTitle: String = "ZIO HTTP API"

  /** Default document version used by `fromEndpoints`. */
  val DefaultVersion: String = "1.0.0"

  private val PrimitiveSchemaNames: Set[String] = Set(
    "BigDecimal",
    "BigInt",
    "Boolean",
    "Byte",
    "Char",
    "Double",
    "Float",
    "Int",
    "Long",
    "Short",
    "String",
    "UUID",
    "Unit",
  )

  private type AnyEndpoint = Endpoint[?, ?, ?, ?, ?]

  /**
   * Generates an OpenAPI document for a single endpoint, using the default
   * title and version.
   */
  def fromEndpoint(endpoint: AnyEndpoint): OpenAPI =
    fromEndpoints(List(endpoint), Info(title = DefaultTitle, version = DefaultVersion))

  /**
   * Generates an OpenAPI document for `endpoints`, using the default title and
   * version.
   */
  def fromEndpoints(endpoints: AnyEndpoint*): OpenAPI =
    fromEndpoints(endpoints.toList, Info(title = DefaultTitle, version = DefaultVersion))

  /**
   * Generates an OpenAPI document for an iterable of endpoints.
   *
   * @param endpoints
   *   the endpoints to document
   * @param title
   *   the OpenAPI `info.title`
   * @param version
   *   the OpenAPI `info.version`
   */
  def fromEndpoints(
    endpoints: Iterable[AnyEndpoint],
    title: String = DefaultTitle,
    version: String = DefaultVersion,
  ): OpenAPI =
    fromEndpoints(endpoints.toList, Info(title = title, version = version))

  /**
   * Generates an OpenAPI document for an iterable of endpoints with the given
   * title and version.
   */
  def fromEndpoints(title: String, version: String, endpoints: Iterable[AnyEndpoint]): OpenAPI =
    fromEndpoints(endpoints.toList, Info(title = title, version = version))

  /**
   * Generates an OpenAPI document for `endpoints` with the given title and
   * version.
   */
  def fromEndpoints(title: String, version: String, endpoints: AnyEndpoint*): OpenAPI =
    fromEndpoints(endpoints.toList, Info(title = title, version = version))

  /**
   * Renders `api` as the blocks JSON AST through the OpenAPI JSON codec.
   */
  def toJson(api: OpenAPI): Json =
    OpenAPICodec.openAPICodec.encodeValue(api)

  /**
   * Renders `api` as compact OpenAPI JSON text.
   */
  def toJsonString(api: OpenAPI): String =
    toJson(api).print

  private def fromEndpoints(endpoints: List[AnyEndpoint], info: Info): OpenAPI =
    new State(info).build(endpoints)

  // ---------------------------------------------------------------------------
  // Generator state and internal models
  // ---------------------------------------------------------------------------

  private final case class PathParamTemplate(name: String, schema: ReferenceOr[SchemaObject], doc: Doc)

  private final case class ParamInfo(
    name: String,
    in: ParameterLocation,
    schema: ReferenceOr[SchemaObject],
    required: Boolean,
    doc: Doc,
    deprecated: Boolean,
  )

  private final case class BodyInfo(
    mediaTypes: List[String],
    schema: ReferenceOr[SchemaObject],
    doc: Doc,
    required: Boolean,
    deprecated: Boolean,
  )

  private final case class HeaderInfo(
    name: String,
    schema: ReferenceOr[SchemaObject],
    required: Boolean,
    doc: Doc,
    deprecated: Boolean,
  )

  private final case class ResponsePart(
    status: Option[String],
    body: Option[BodyInfo],
    headers: List[HeaderInfo],
    docs: List[Doc],
  )

  private final class SchemaRegistry {
    private val entries: mutable.LinkedHashMap[String, SchemaObject] = mutable.LinkedHashMap.empty

    def ref[A](schema: Schema[A]): ReferenceOr[SchemaObject] =
      if (OpenApiGen.PrimitiveSchemaNames.contains(schema.schemaName))
        ReferenceOr.Value(schema.toOpenAPISchema)
      else {
        val (reference, (name, schemaObject)) = schema.toRefSchema
        if (!entries.contains(name)) entries.put(name, schemaObject)
        reference
      }

    def result: ChunkMap[String, ReferenceOr[SchemaObject]] =
      ChunkMap.from(entries.toVector.sortBy(_._1).map { case (name, schema) =>
        name -> (ReferenceOr.Value(schema): ReferenceOr[SchemaObject])
      })
  }

  private final class MutablePathItem {
    private var getOp: Option[Operation]     = None
    private var putOp: Option[Operation]     = None
    private var postOp: Option[Operation]    = None
    private var deleteOp: Option[Operation]  = None
    private var optionsOp: Option[Operation] = None
    private var headOp: Option[Operation]    = None
    private var patchOp: Option[Operation]   = None
    private var traceOp: Option[Operation]   = None

    def set(method: Method, operation: Operation): Unit =
      method match {
        case Method.GET     => getOp = Some(operation)
        case Method.PUT     => putOp = Some(operation)
        case Method.POST    => postOp = Some(operation)
        case Method.DELETE  => deleteOp = Some(operation)
        case Method.OPTIONS => optionsOp = Some(operation)
        case Method.HEAD    => headOp = Some(operation)
        case Method.PATCH   => patchOp = Some(operation)
        case Method.TRACE   => traceOp = Some(operation)
        case _              => ()
      }

    def result: PathItem =
      PathItem(
        get = getOp,
        put = putOp,
        post = postOp,
        delete = deleteOp,
        options = optionsOp,
        head = headOp,
        patch = patchOp,
        trace = traceOp,
      )
  }

  private final class State(info: Info) {
    private val schemas         = new SchemaRegistry
    private val securitySchemes = mutable.LinkedHashMap.empty[String, SecurityScheme]
    private val paths           = mutable.LinkedHashMap.empty[String, MutablePathItem]
    private val tagNames        = mutable.LinkedHashSet.empty[String]

    def build(endpoints: List[AnyEndpoint]): OpenAPI = {
      endpoints.foreach(addEndpoint)
      val pathsMap   = ChunkMap.from(paths.toList.sortBy(_._1).map { case (path, item) =>
        path -> item.result
      })
      val components = Components(
        schemas = schemas.result,
        securitySchemes = ChunkMap.from(securitySchemes.toList.sortBy(_._1).map { case (name, scheme) =>
          name -> (ReferenceOr.Value(scheme): ReferenceOr[SecurityScheme])
        }),
      )
      OpenAPI(
        openapi = OpenApiVersion,
        info = info,
        paths = Some(Paths(paths = pathsMap)),
        components = Some(components),
        tags = Chunk.fromIterable(tagNames.toList.sorted.map(Tag(_))),
      )
    }

    private def addEndpoint(endpoint: AnyEndpoint): Unit = {
      val route                      = endpoint.route
      val metadata                   = route.doc.metadata ++ endpoint.doc.metadata
      val summary                    = metadata.get("summary").map(parseDoc)
      val desc                       = metadata
        .get("description")
        .map(parseDoc)
        .orElse(nonEmptyDoc(endpoint.doc))
        .orElse(nonEmptyDoc(route.doc))
      val opId                       = metadata.get("operationId").orElse(metadata.get("operation-id"))
      val tags                       = parseTags(metadata)
      val isDeprecated               = metadata.get("deprecated").exists(_.equalsIgnoreCase("true"))
      val authType                   = endpoint.auth.asInstanceOf[AuthType]
      val authReqs                   = authRequirements(authType)
      val authStatus                 = if (isNoneAuth(authType)) None else Some(authType.unauthorizedStatus)
      val (inputParams, inputBodies) = walkRequest(endpoint.input, required = true)
      val outputParts                = walkResponse(endpoint.output)
      val errorParts                 = walkResponse(endpoint.error)
      val methods                    = supportedMethods(route.method)
      val alternatives               = pathAlternatives(route.pathCodec)

      alternatives.foreach { pathCodec =>
        val template = pathTemplate(pathCodec)
        methods.foreach { method =>
          val parameters  = buildParameters(template.params, inputParams)
          val requestBody = buildRequestBody(inputBodies)
          val responses   = buildResponses(outputParts, errorParts, authStatus)
          val operation   = Operation(
            responses = responses,
            tags = Chunk.fromIterable(tags),
            summary = summary,
            description = desc,
            operationId = opId,
            parameters = Chunk.fromIterable(parameters.map(p => ReferenceOr.Value(p): ReferenceOr[Parameter])),
            requestBody = requestBody,
            deprecated = isDeprecated,
            security = Chunk.fromIterable(authReqs),
          )
          paths.getOrElseUpdate(template.path, new MutablePathItem).set(method, operation)
          tags.foreach(tagNames.add)
        }
      }
    }

    private def buildParameters(
      pathParams: List[PathParamTemplate],
      inputParams: List[ParamInfo],
    ): List[Parameter] = {
      val pathEntries   = pathParams.map { param =>
        ParamInfo(
          name = param.name,
          in = ParameterLocation.Path,
          schema = param.schema,
          required = true,
          doc = param.doc,
          deprecated = false,
        )
      }
      val queryEntries  = inputParams.filter(_.in == ParameterLocation.Query).sortBy(_.name)
      val headerEntries = inputParams.filter(_.in == ParameterLocation.Header).sortBy(_.name)
      (pathEntries ++ queryEntries ++ headerEntries)
        .distinctBy(param => (param.in, param.name))
        .map(toParameter)
    }

    private def toParameter(param: ParamInfo): Parameter =
      Parameter(
        name = param.name,
        in = param.in,
        description = nonEmptyDoc(param.doc),
        required = param.required,
        deprecated = param.deprecated,
        schema = Some(param.schema),
      )

    private def buildRequestBody(bodies: List[BodyInfo]): Option[ReferenceOr[RequestBody]] =
      if (bodies.isEmpty) None
      else {
        val content     = mutable.LinkedHashMap.empty[String, MediaType]
        bodies.foreach { body =>
          body.mediaTypes.foreach { mediaType =>
            if (!content.contains(mediaType))
              content.put(mediaType, MediaType(schema = Some(body.schema)))
          }
        }
        val description = bodies.flatMap(body => nonEmptyDoc(body.doc)).headOption
        Some(
          ReferenceOr.Value(
            RequestBody(
              content = ChunkMap.from(content.toList.sortBy(_._1)),
              description = description,
              required = bodies.exists(_.required),
            ),
          ),
        )
      }

    private def buildResponses(
      outputParts: List[ResponsePart],
      errorParts: List[ResponsePart],
      authStatus: Option[Status],
    ): Responses = {
      val grouped = mutable.LinkedHashMap.empty[String, List[ResponsePart]]

      def add(parts: List[ResponsePart], defaultStatus: String): Unit =
        parts.foreach { part =>
          val key = part.status.getOrElse(defaultStatus)
          grouped.update(key, grouped.getOrElse(key, Nil) :+ part)
        }

      add(outputParts, "200")
      add(errorParts, "default")
      if (outputParts.isEmpty && !grouped.contains("200")) grouped.update("200", Nil)

      val authKey = authStatus.map(_.code.toString)
      val keys    = (grouped.keySet ++ authKey).toList.sortWith(statusKeyOrder)
      val entries = keys.map { key =>
        val response = grouped.get(key) match {
          case Some(parts) => buildResponse(key, parts)
          case None        => Response(description = statusDescription(key))
        }
        key -> (ReferenceOr.Value(response): ReferenceOr[Response])
      }
      Responses(responses = ChunkMap.from(entries))
    }

    private def buildResponse(statusKey: String, parts: List[ResponsePart]): Response = {
      val bodies         = parts.flatMap(_.body)
      val contentEntries = bodies
        .flatMap(body => body.mediaTypes.map(mediaType => mediaType -> body.schema))
        .distinctBy(_._1)
        .sortBy(_._1)
        .map { case (mediaType, schema) => mediaType -> MediaType(schema = Some(schema)) }
      val headerEntries  = mutable.LinkedHashMap.empty[String, HeaderInfo]
      parts.flatMap(_.headers).foreach { header =>
        if (!headerEntries.contains(header.name)) headerEntries.put(header.name, header)
      }
      val headers        = ChunkMap.from(headerEntries.toList.sortBy(_._1).map { case (name, header) =>
        name -> (ReferenceOr.Value(
          Header(
            description = nonEmptyDoc(header.doc),
            required = header.required,
            deprecated = header.deprecated,
            schema = Some(header.schema),
          ),
        ): ReferenceOr[Header])
      })
      val description    = parts
        .flatMap(_.docs)
        .collectFirst { case doc if doc.blocks.nonEmpty => doc }
        .getOrElse(statusDescription(statusKey))
      Response(
        description = description,
        headers = headers,
        content = ChunkMap.from(contentEntries),
      )
    }

    private def pathTemplate(codec: PathCodec[?]): PathParamTemplateResult = {
      val rendered     = PathCodec.render(codec)
      val hasTrailing  = rendered.endsWith("...")
      val rawPath      =
        if (hasTrailing) rendered.dropRight(3) + "{pathWildcard}"
        else rendered
      val path         =
        if (rawPath.isEmpty) "/"
        else if (rawPath.startsWith("/")) rawPath
        else "/" + rawPath
      val collected    = collectPathParams(codec)
      val withTrailing =
        if (hasTrailing && !collected.exists(_.name == "pathWildcard"))
          collected :+ PathParamTemplate("pathWildcard", schemas.ref(Schema[String]), Doc.empty)
        else collected
      val seen         = mutable.HashSet.empty[String]
      val unique       = withTrailing.filter(param => seen.add(param.name))
      PathParamTemplateResult(path, unique)
    }

    private final case class PathParamTemplateResult(path: String, params: List[PathParamTemplate])

    private def collectPathParams(codec: PathCodec[?]): List[PathParamTemplate] =
      codec match {
        case segment: PathCodec.Segment[?]        => segmentParams(segment.segment)
        case concat: PathCodec.Concat[?, ?, ?]    =>
          collectPathParams(concat.left) ++ collectPathParams(concat.right)
        case transform: PathCodec.Transform[?, ?] => collectPathParams(transform.codec)
        case ignored: PathCodec.Ignored[?]        => collectPathParams(ignored.codec)
        case fallback: PathCodec.Fallback         =>
          collectPathParams(fallback.left) ++ collectPathParams(fallback.right)
      }

    private def segmentParams(segment: SegmentCodec[?]): List[PathParamTemplate] =
      segment match {
        case boolSeg: SegmentCodec.BoolSeg[?]         =>
          List(PathParamTemplate(boolSeg.name, schemas.ref(Schema[Boolean]), boolSeg.doc))
        case intSeg: SegmentCodec.IntSeg[?]           =>
          List(PathParamTemplate(intSeg.name, schemas.ref(Schema[Int]), intSeg.doc))
        case longSeg: SegmentCodec.LongSeg[?]         =>
          List(PathParamTemplate(longSeg.name, schemas.ref(Schema[Long]), longSeg.doc))
        case stringSeg: SegmentCodec.StringSeg[?]     =>
          List(PathParamTemplate(stringSeg.name, schemas.ref(Schema[String]), stringSeg.doc))
        case uuidSeg: SegmentCodec.UUIDSeg[?]         =>
          List(PathParamTemplate(uuidSeg.name, schemas.ref(Schema[java.util.UUID]), uuidSeg.doc))
        case combined: SegmentCodec.Combined[?, ?, ?] =>
          segmentParams(combined.left) ++ segmentParams(combined.right)
        case _                                        => Nil
      }

    private def walkRequest(
      codec: HttpCodec[CodecKind.Request, ?],
      required: Boolean,
    ): (List[ParamInfo], List[BodyInfo]) =
      (codec: HttpCodec[CodecKind.Request, ?] @unchecked) match {
        case HttpCodec.Empty                                                     => (Nil, Nil)
        case query: HttpCodec.Query[a] @unchecked                                =>
          val param = ParamInfo(
            name = query.name,
            in = ParameterLocation.Query,
            schema = schemas.ref(query.schema),
            required = required && query.default.isEmpty,
            doc = query.doc,
            deprecated = query.deprecated.isDefined,
          )
          (List(param), Nil)
        case header: HttpCodec.Header[CodecKind.Request, a] @unchecked           =>
          val param = ParamInfo(
            name = header.name,
            in = ParameterLocation.Header,
            schema = schemas.ref(header.schema),
            required = required && header.default.isEmpty,
            doc = header.doc,
            deprecated = header.deprecated.isDefined,
          )
          (List(param), Nil)
        case body: HttpCodec.Body[CodecKind.Request, a] @unchecked               =>
          val info = BodyInfo(
            mediaTypes = mediaTypeNames(body.mediaTypes),
            schema = schemas.ref(body.schema),
            doc = body.doc,
            required = required,
            deprecated = body.deprecated.isDefined,
          )
          (Nil, List(info))
        case combine: HttpCodec.Combine[CodecKind.Request, a, b, c] @unchecked   =>
          val left  = walkRequest(combine.left, required)
          val right = walkRequest(combine.right, required)
          (left._1 ++ right._1, left._2 ++ right._2)
        case fallback: HttpCodec.Fallback[CodecKind.Request, a, b, c] @unchecked =>
          val left  = walkRequest(fallback.left, required = false)
          val right = walkRequest(fallback.right, required = false)
          (left._1 ++ right._1, left._2 ++ right._2)
      }

    private def walkResponse(codec: HttpCodec[CodecKind.Response, ?]): List[ResponsePart] =
      (codec: HttpCodec[CodecKind.Response, ?] @unchecked) match {
        case HttpCodec.Empty                                                      => Nil
        case body: HttpCodec.Body[CodecKind.Response, a] @unchecked               =>
          val info = BodyInfo(
            mediaTypes = mediaTypeNames(body.mediaTypes),
            schema = schemas.ref(body.schema),
            doc = body.doc,
            required = true,
            deprecated = body.deprecated.isDefined,
          )
          List(ResponsePart(None, Some(info), Nil, List(body.doc)))
        case statusCodec: HttpCodec.StatusCodec @unchecked                        =>
          val statusKey = statusCodec.status.toOption.map(_.code.toString)
          List(ResponsePart(statusKey, None, Nil, List(statusCodec.doc)))
        case header: HttpCodec.Header[CodecKind.Response, a] @unchecked           =>
          val headerInfo = HeaderInfo(
            name = header.name,
            schema = schemas.ref(header.schema),
            required = header.default.isEmpty,
            doc = header.doc,
            deprecated = header.deprecated.isDefined,
          )
          List(ResponsePart(None, None, List(headerInfo), List(header.doc)))
        case combine: HttpCodec.Combine[CodecKind.Response, a, b, c] @unchecked   =>
          combineResponseParts(walkResponse(combine.left), walkResponse(combine.right))
        case fallback: HttpCodec.Fallback[CodecKind.Response, a, b, c] @unchecked =>
          walkResponse(fallback.left) ++ walkResponse(fallback.right)
      }

    private def combineResponseParts(left: List[ResponsePart], right: List[ResponsePart]): List[ResponsePart] =
      if (left.isEmpty) right
      else if (right.isEmpty) left
      else
        for {
          l <- left
          r <- right
        } yield ResponsePart(
          status = l.status.orElse(r.status),
          body = l.body.orElse(r.body),
          headers = l.headers ++ r.headers,
          docs = l.docs ++ r.docs,
        )

    private def authRequirements(auth: AuthType): List[SecurityRequirement] = {
      def register(name: String, scheme: SecurityScheme): String = {
        if (!securitySchemes.contains(name)) securitySchemes.put(name, scheme)
        name
      }

      def loop(current: AuthType): List[SecurityRequirement] =
        current match {
          case AuthType.None                      => Nil
          case AuthType.Basic                     =>
            val name = register("Basic", SecurityScheme.HTTP(scheme = "basic"))
            List(SecurityRequirement(ChunkMap.from(List(name -> Chunk.empty[String]))))
          case AuthType.Bearer                    =>
            val name = register("Bearer", SecurityScheme.HTTP(scheme = "bearer"))
            List(SecurityRequirement(ChunkMap.from(List(name -> Chunk.empty[String]))))
          case AuthType.Digest                    =>
            val name = register("Digest", SecurityScheme.HTTP(scheme = "digest"))
            List(SecurityRequirement(ChunkMap.from(List(name -> Chunk.empty[String]))))
          case custom: AuthType.Custom[?]         =>
            val entries = authLeaves(custom.codec)
              .distinctBy(_._1)
              .sortBy(_._1)
              .map { case (name, location) =>
                val schemeName = register(name, SecurityScheme.APIKey(name = name, in = location))
                schemeName -> Chunk.empty[String]
              }
            if (entries.isEmpty) Nil
            else List(SecurityRequirement(ChunkMap.from(entries)))
          case or: AuthType.Or[?, ?, ?]           =>
            loop(or.left) ++ loop(or.right)
          case withStatus: AuthType.WithStatus[?] =>
            loop(withStatus.authType)
          case scoped: AuthType.Scoped[?]         =>
            val scopes = Chunk.fromIterable(scoped.scopes)
            loop(scoped.inner).map { requirement =>
              val entries = requirement.requirements.toChunk.toList.map { case (name, _) => name -> scopes }
                .sortBy(_._1)
              SecurityRequirement(ChunkMap.from(entries))
            }
        }

      loop(auth)
        .distinctBy(req => req.requirements.toChunk.toList.map(_._1).sorted.mkString(","))
        .sortBy(req => req.requirements.toChunk.toList.map(_._1).sorted.mkString(","))
    }

    private def authLeaves(codec: HttpCodec[CodecKind.Request, ?]): List[(String, APIKeyLocation)] =
      (codec: HttpCodec[CodecKind.Request, ?] @unchecked) match {
        case HttpCodec.Empty                                                     => Nil
        case query: HttpCodec.Query[a] @unchecked                                =>
          List(query.name -> APIKeyLocation.Query)
        case header: HttpCodec.Header[CodecKind.Request, a] @unchecked           =>
          val location =
            if (header.name.equalsIgnoreCase("cookie")) APIKeyLocation.Cookie
            else APIKeyLocation.Header
          List(header.name -> location)
        case body: HttpCodec.Body[CodecKind.Request, a] @unchecked               =>
          val _ = body
          Nil
        case combine: HttpCodec.Combine[CodecKind.Request, a, b, c] @unchecked   =>
          authLeaves(combine.left) ++ authLeaves(combine.right)
        case fallback: HttpCodec.Fallback[CodecKind.Request, a, b, c] @unchecked =>
          authLeaves(fallback.left) ++ authLeaves(fallback.right)
      }
  }

  // ---------------------------------------------------------------------------
  // Shared helpers
  // ---------------------------------------------------------------------------

  private val SupportedMethods: List[Method] = List(
    Method.GET,
    Method.POST,
    Method.PUT,
    Method.DELETE,
    Method.PATCH,
    Method.HEAD,
    Method.OPTIONS,
    Method.TRACE,
  )

  private def supportedMethods(method: Method): List[Method] =
    method match {
      case Method.ANY                                => SupportedMethods
      case methods: Method.Methods                   => SupportedMethods.filter(methods.methods.contains)
      case other if SupportedMethods.contains(other) => List(other)
      case _                                         => Nil
    }

  private def pathAlternatives(pathCodec: PathCodec[?]): List[PathCodec[?]] =
    try {
      val alternatives = pathCodec.alternatives
      if (alternatives.isEmpty) List(pathCodec) else alternatives
    } catch {
      case NonFatal(_) => List(pathCodec)
    }

  private def mediaTypeNames(mediaTypes: Chunk[BlockMediaType]): List[String] =
    if (mediaTypes.isEmpty) List("application/json")
    else mediaTypes.toList.map(_.fullType).distinct.sorted

  private def parseDoc(text: String): Doc = {
    val trimmed = Option(text).map(_.trim).getOrElse("")
    if (trimmed.isEmpty) Doc.empty
    else Parser.parse(trimmed).getOrElse(Doc.empty)
  }

  private def nonEmptyDoc(doc: Doc): Option[Doc] =
    if (doc.blocks.isEmpty) None else Some(doc)

  private def parseTags(metadata: Map[String, String]): List[String] =
    metadata
      .get("tags")
      .orElse(metadata.get("tag"))
      .toList
      .flatMap(_.split(",").toList.map(_.trim).filter(_.nonEmpty))
      .distinct

  private def statusDescription(statusKey: String): Doc =
    if (statusKey == "default") parseDoc("Default response")
    else {
      val text = statusKey.toIntOption
        .map(code => Status.fromInt(code).text)
        .filter(_.nonEmpty)
        .getOrElse("Response")
      parseDoc(text)
    }

  private def statusKeyOrder(a: String, b: String): Boolean = {
    def rank(key: String): (Int, Int, String) =
      if (key == "default") (2, 0, key)
      else
        key.toIntOption match {
          case Some(code) => (0, code, key)
          case None       => (1, 0, key)
        }

    val left  = rank(a)
    val right = rank(b)
    if (left._1 != right._1) left._1 < right._1
    else if (left._2 != right._2) left._2 < right._2
    else left._3 < right._3
  }

  private def isNoneAuth(auth: AuthType): Boolean =
    auth match {
      case AuthType.None                      => true
      case withStatus: AuthType.WithStatus[?] => isNoneAuth(withStatus.authType)
      case scoped: AuthType.Scoped[?]         => isNoneAuth(scoped.inner)
      case _                                  => false
    }
}
