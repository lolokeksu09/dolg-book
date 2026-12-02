package dev.ventry.raschet.sync

import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** No production endpoint, custom trust manager, redirects or user-provided paths.
 * A trusted environment owner supplies the exact HTTPS origin once. */
internal class SharedBookFixedOrigin(origin:String) {
    private val base=URI(origin)
    init {
        require(base.scheme=="https"&&base.host!=null&&base.userInfo==null&&
            base.rawQuery==null&&base.rawFragment==null&&
            (base.rawPath.isNullOrEmpty()||base.rawPath=="/")&&
            (base.port==-1||base.port in 1..65535))
    }
    fun open(path:String):HttpsURLConnection {
        require(path.startsWith("/v2/books/")&&!path.contains('%')&&!path.contains('\\')&&
            !path.contains('?')&&!path.contains('#')&&
            path.split('/').none{it=="."||it==".."})
        val target=URI("https",null,base.host,base.port,path,null,null)
        return (target.toURL().openConnection() as HttpsURLConnection).apply {
            instanceFollowRedirects=false
        }
    }
}
