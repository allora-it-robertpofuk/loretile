(ns loretile.server.embed
  "The local embedding model, for a server with no [:llm :embed-url]: the
   same ONNX file and tokenizer the browser runs (public/models/<id>/, from
   `make model`), so a vector made here and one made in a browser compare.
   The steps are transformers.js's `feature-extraction` with
   {pooling: 'mean', normalize: true}: tokenize, run, mean over the tokens
   the attention mask keeps, L2-normalize.

   Answers /api/embed in the OpenAI shape the browser already reads."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [loretile.server.config :as config]
            [loretile.server.log :refer [log]])
  (:import (ai.djl.huggingface.tokenizers Encoding HuggingFaceTokenizer)
           (ai.onnxruntime OnnxTensor OrtEnvironment OrtSession OrtSession$Result)
           (java.io File)
           (java.nio.file Path)
           (java.util Map)))

(defn model-dir ^File [cfg]
  (let [id (get-in cfg [:embed :local-model])]
    (when (seq id)
      (File. (str (get-in cfg [:server :public-dir]) "/models/" id)))))

(defn- onnx-file ^File [^File dir] (File. dir "onnx/model_quantized.onnx"))

(defn available?
  "The model's files are where the config says."
  [cfg]
  (boolean (some-> (model-dir cfg) onnx-file .isFile)))

(defn- max-length [^File dir]
  (or (some-> (File. dir "tokenizer_config.json") slurp json/read-str (get "model_max_length")) 512))

(defn- open [^File dir]
  (let [env (doto (OrtEnvironment/getEnvironment) (.setTelemetry false))]
    {:dir dir
     :env env
     :session (.createSession env (str (onnx-file dir)) (ai.onnxruntime.OrtSession$SessionOptions.))
     :tokenizer (HuggingFaceTokenizer/newInstance
                 (Path/of (str (File. dir "tokenizer.json")) (into-array String []))
                 {"truncation" "true" "padding" "true" "maxLength" (str (max-length dir))})}))

(defonce ^:private loaded (atom nil))

(defn- model []
  (let [dir (model-dir @config/current)]
    (locking loaded
      (when-not (= dir (:dir @loaded))
        (some-> @loaded :session (.close))
        (reset! loaded (open dir))
        (log "local embedding model" (str dir)))
      @loaded)))

(defn- mean-pool
  "One normalized vector from token states [tokens][dims] and a mask."
  [^"[[F" states ^longs mask]
  (let [dims (alength ^floats (aget states 0))
        sum (double-array dims)
        kept (reduce (fn [n t]
                       (if (zero? (aget mask t))
                         n
                         (let [^floats row (aget states t)]
                           (dotimes [d dims] (aset sum d (+ (aget sum d) (aget row d))))
                           (inc n))))
                     0 (range (alength mask)))
        mean (mapv #(/ % (max kept 1)) sum)
        norm (Math/sqrt (reduce + (map #(* % %) mean)))]
    (mapv #(/ % (max norm 1e-12)) mean)))

(defn embed
  "texts → [{:vec [floats] :tokens n}], in order."
  [texts]
  (let [{:keys [^OrtEnvironment env ^OrtSession session ^HuggingFaceTokenizer tokenizer]} (model)
        ^"[Lai.djl.huggingface.tokenizers.Encoding;" encs (.batchEncode tokenizer ^java.util.List (vec texts))
        rows (fn [f] (into-array (map f encs)))
        ids (rows #(.getIds ^Encoding %))
        masks (rows #(.getAttentionMask ^Encoding %))
        inputs (cond-> {"input_ids" ids "attention_mask" masks}
                 (.containsKey (.getInputInfo session) "token_type_ids")
                 (assoc "token_type_ids" (rows #(.getTypeIds ^Encoding %))))
        tensors (into {} (for [[k v] inputs] [k (OnnxTensor/createTensor env v)]))]
    (try
      (with-open [^OrtSession$Result r (.run session ^Map tensors)]
        (let [^"[[[F" states (.getValue ^OnnxTensor (.get r 0))]
          (mapv (fn [i] {:vec (mean-pool (aget states i) (aget ^"[[J" masks i))
                         :tokens (count (filter pos? (aget ^"[[J" masks i)))})
                (range (alength encs)))))
      (finally (run! #(.close ^OnnxTensor %) (vals tensors))))))

(defn openai-response
  "/embeddings answered for `input` (a string or a list of them)."
  [{:strs [input]}]
  (let [texts (if (string? input) [input] (vec input))
        out (if (seq texts) (embed texts) [])]
    {"object" "list"
     "model" (config/get-in-config [:embed :local-model])
     "data" (map-indexed (fn [i {:keys [vec]}] {"object" "embedding" "index" i "embedding" vec}) out)
     "usage" {"prompt_tokens" 0 "total_tokens" 0}}))

(defn read-request [^java.io.InputStream in]
  (json/read (io/reader in :encoding "UTF-8")))

(defn write-response ^bytes [m]
  (.getBytes ^String (json/write-str m) "UTF-8"))
