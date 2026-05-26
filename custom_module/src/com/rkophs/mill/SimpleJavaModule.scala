package com.rkophs.mill
import mill.*, javalib.*
import mill.api.{BuildCtx, Module, PrecompiledModule}

class SimpleJavaModule(val scriptConfig: PrecompiledModule.Config)
    extends JavaModule with PrecompiledModule {

  override lazy val millDiscover = mill.api.Discover[this.type]

  lazy val allModuleSegments =
    BuildCtx.rootModule
      .asInstanceOf[Module]
      .moduleInternal
      .modules
      .map(_.moduleSegments)

  def listModules = Task { allModuleSegments.map(_.render) }

  override def moduleDeps: Seq[JavaModule] = {
    def sibling(name: String): Seq[JavaModule] =
      BuildCtx.rootModule
        .asInstanceOf[Module]
        .moduleInternal
        .modules
        .collect { case m: SimpleJavaModule if m.moduleSegments.last.value == name => m }
        .toSeq

    moduleSegments.last.value match {
      case "foo" => sibling("bar")
      case _ => Seq.empty
    }
  }

  def listModuleDeps = Task {
    moduleDeps.map(_.moduleSegments.render)
  }
}
